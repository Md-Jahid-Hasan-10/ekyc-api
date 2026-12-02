package com.ekyc.api.gateway;

import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Reads a tenant's configured frame origins from {@code client.client_settings}.
 *
 * <p><strong>WHY A PLAIN QUERY AND NOT A SECURITY DEFINER FUNCTION.</strong> The API key
 * lookup needs one, because it runs BEFORE the tenant is known — the key resolves TO the
 * tenant. This lookup runs the other way round: by the time it is called the tenant IS
 * known, {@code app.client_id} has been set, and the table's RLS policy applies normally.
 *
 * <p>So this is an ordinary tenant-scoped query, and it inherits the ordinary tenant
 * isolation: it can only ever read the settings row of the tenant it is asked about, and a
 * bug that passed the wrong client id would read nothing rather than another tenant's
 * configuration.
 *
 * <p><strong>WHY NO CACHE.</strong> The API key lookup is cached because it happens on every
 * request and a key's resolution is stable for minutes. This lookup happens once per
 * response that serves the flow, and — more importantly — <strong>a frame-origin list that
 * is stale is a security hole</strong>. A tenant that removes an origin expects the removal
 * to take effect; a cached list would keep the removed origin working for the length of the
 * cache TTL. The query is indexed by the primary key, so it is a single indexed read.
 *
 * <p><strong>WHY A MISSING ROW IS AN EMPTY LIST AND NOT AN ERROR.</strong> A tenant with no
 * settings row has configured no origins, and the interceptor's job is to block framing. An
 * empty list is the answer, and it is the safe one. Throwing would turn a missing
 * configuration into a 500 on every request the tenant serves.
 *
 * <p><strong>WHY THE LOOKUP RUNS IN ITS OWN TRANSACTION, WITH THE TENANT SET.</strong>
 * This is the second time this platform has been bitten by the same thing, and the shape is
 * worth recording exactly.
 *
 * <p>{@code client.client_settings} has an RLS policy that reads the tenant from
 * {@code current_setting('app.client_id', true)}. Without that setting the policy matches
 * no rows — RLS fails CLOSED, which is correct and is exactly what makes the bug silent.
 *
 * <p>The obvious design was: the interceptor asks for the tenant's origins, and the
 * tenant's origins are read by a plain tenant-scoped query, because "the tenant IS known at
 * this point, so the ordinary RLS policy applies normally". That reasoning was wrong, and
 * the measured proof is short:
 *
 * <pre>
 *   -- no tenant setting:
 *   SELECT count(*) FROM client.client_settings;                          -- 0
 *   -- with the tenant setting:
 *   BEGIN; SELECT set_config('app.client_id', '&lt;the client&gt;', true);
 *   SELECT count(*) FROM client.client_settings;                          -- 1
 * </pre>
 *
 * <p>The RLS policy was working perfectly and the lookup was impossible. The symptom was
 * that every tenant got the strict default policy — no {@code frame-ancestors} directive —
 * so the bank's portal could not frame the hosted flow, on every response, with nothing in
 * the logs.
 *
 * <p><strong>WHY "THE TENANT IS KNOWN" IS NOT ENOUGH.</strong> Knowing the tenant and
 * having the DATABASE know the tenant are two different things. The database learns it
 * from a session setting, and that setting is applied by
 * {@code TenantContextInterceptor} — which does it inside a transaction, because the
 * setting is transaction-scoped ({@code is_local = true}) and must not outlive the
 * transaction on a pooled connection.
 *
 * <p>And this lookup happens in {@code preHandle} — BEFORE the handler and therefore before
 * any handler-driven transaction exists. There is no transaction to scope a setting to.
 *
 * <p>So the lookup takes responsibility for its own transaction: it opens one on the
 * CLIENT schema's DataSource, applies the tenant setting inside it, reads the row, and
 * closes it. The setting is discarded with the transaction, exactly as trap #3 requires.
 *
 * <p><strong>WHY IT IS NOT A SECURITY DEFINER FUNCTION.</strong> That is the answer for
 * the API-key lookup, which runs BEFORE the tenant is known and so cannot set the setting
 * at all. Here the tenant IS known, so the ordinary mechanism works and the ordinary RLS
 * policy still guards the row. A SECURITY DEFINER function here would widen the
 * escape hatch for no reason.
 */
public class FrameOriginSettingsResolver implements FrameAncestorsInterceptor.FrameOriginResolver {

    /**
     * The lookup.
     *
     * <p>{@code allowed_frame_origins} is a jsonb array of strings. It is read as a string
     * and parsed, because the driver would hand a jsonb column back as a {@code PGobject}
     * whose exact type depends on the driver version — and the platform does not take a
     * dependency on the driver's jsonb handling to keep one header correct.
     */
    private static final String LOOKUP_SQL = """
            SELECT allowed_frame_origins::text
            FROM client.client_settings
            WHERE client_id = ?
            """;

    /**
     * Applies the tenant to the connection.
     *
     * <p>Transaction-scoped ({@code is_local = true}), so it is discarded when the
     * transaction ends and can never survive on the pooled connection.
     */
    private static final String SET_CONFIG_SQL = """
            SELECT set_config('app.client_id', ?, true)
            """;

    private final JdbcTemplate clientJdbcTemplate;

    private final org.springframework.transaction.support.TransactionTemplate transactionTemplate;

    public FrameOriginSettingsResolver(
            @org.springframework.beans.factory.annotation.Qualifier("clientJdbcTemplate")
            JdbcTemplate clientJdbcTemplate) {
        this.clientJdbcTemplate = clientJdbcTemplate;

        // The transaction manager is built from the template's OWN DataSource, so the
        // transaction and the query are guaranteed to run on the SAME connection — and
        // that connection is the client schema's, bound to `ekyc_client_app`.
        //
        // Taking the DataSource from the template rather than injecting it separately is
        // deliberate: it removes any possibility of the transaction being opened on one
        // pool and the query running on another, which is the failure mode where the
        // tenant setting lands on a connection the query does not use.
        this.transactionTemplate = new org.springframework.transaction.support.TransactionTemplate(
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(
                        clientJdbcTemplate.getDataSource()));
    }

    @Override
    public List<String> resolveFrameOrigins(UUID clientId) {
        if (clientId == null) {
            return List.of();
        }

        List<String> raw = transactionTemplate.execute(status -> {
            // The tenant goes in FIRST, inside the transaction, so that the SELECT below
            // runs with the RLS policy satisfied.
            clientJdbcTemplate.queryForObject(
                    SET_CONFIG_SQL, String.class, clientId.toString());

            return clientJdbcTemplate.query(
                    LOOKUP_SQL,
                    (resultSet, rowNum) -> resultSet.getString(1),
                    clientId);
        });

        if (raw == null || raw.isEmpty() || raw.get(0) == null) {
            return List.of();
        }
        return parseJsonArray(raw.get(0));
    }

    /**
     * Parses a jsonb array of strings into a list.
     *
     * <p><strong>WHY THIS IS HAND-PARSED AND NOT A JSON LIBRARY.</strong> The value comes
     * from the tenant's own configuration, so it is untrusted input, and a JSON parser is a
     * large piece of code to hand untrusted input to for the sake of reading a list of
     * strings. The parse below recognises exactly one shape — a flat array of quoted strings
     * — and returns an empty list for anything else.
     *
     * <p>And that is not a limitation in practice: the value was WRITTEN by the platform's
     * own code, which writes a jsonb array of strings. The malformed case is a tenant who
     * edited the row by hand, and the right answer for that is "no origins", which is the
     * restrictive one.
     *
     * <p>Every extracted element is then put through the interceptor's own origin
     * validation, so even a value that parsed into something odd cannot put a semicolon
     * into the header.
     *
     * @param json the raw jsonb text
     * @return the strings, or an empty list
     */
    static List<String> parseJsonArray(String json) {
        String trimmed = json == null ? "" : json.trim();
        if (trimmed.length() < 2 || trimmed.charAt(0) != '['
                || trimmed.charAt(trimmed.length() - 1) != ']') {
            return List.of();
        }

        String body = trimmed.substring(1, trimmed.length() - 1).trim();
        if (body.isEmpty()) {
            return List.of();
        }

        List<String> values = new java.util.ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean inString = false;
        boolean escaped = false;

        for (int i = 0; i < body.length(); i++) {
            char c = body.charAt(i);

            if (inString) {
                if (escaped) {
                    current.append(c);
                    escaped = false;
                } else if (c == '\\') {
                    escaped = true;
                } else if (c == '"') {
                    values.add(current.toString());
                    current.setLength(0);
                    inString = false;
                } else {
                    current.append(c);
                }
                continue;
            }

            if (c == '"') {
                inString = true;
            } else if (c == ',') {
                // A comma outside a string. Anything before it that was not a quoted
                // string is not part of a flat array of strings, so the whole value is
                // rejected rather than half-understood.
                if (!current.isEmpty()) {
                    return List.of();
                }
            } else if (!Character.isWhitespace(c)) {
                // A non-string token — a number, `true`, `null`, an object. Not the shape
                // this column holds.
                return List.of();
            }
        }

        if (inString) {
            // An unterminated string. The value is malformed.
            return List.of();
        }
        return values;
    }
}
