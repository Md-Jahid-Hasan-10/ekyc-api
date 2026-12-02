package com.ekyc.api.common;

import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * A {@link JdbcTemplate} wrapper that makes it impossible to query the wrong schema, and
 * impossible to query without a tenant.
 *
 * <p><strong>THIS IS THE PATTERN YAMIN COPIES INTO EVERY ONE OF HIS WORKER MODULES</strong> —
 * hand-off H2. The worker already carries a copy of the sibling pattern; when the two are
 * reconciled, this class is the source of truth.
 *
 * <p><strong>WHAT IT GUARANTEES.</strong> Two things, and they are different things:
 *
 * <ol>
 *   <li><strong>The schema.</strong> Every table name is qualified with the schema this
 *       instance is bound to. The role's grants already stop a cross-schema query — that is
 *       the outer wall, enforced by Postgres. This is the inner wall: it makes the query
 *       <em>explicitly</em> correct, so it cannot silently hit the wrong schema even where
 *       the role happens to have access. A role with access to two schemas could still write
 *       an unqualified {@code SELECT count(*) FROM clients} that resolves to whichever
 *       schema the search path put first. This class removes the ambiguity.
 *   <li><strong>The tenant.</strong> A query without a tenant context must never silently
 *       run. RLS fails closed — an unset {@code app.client_id} yields zero rows rather than
 *       every row — so a missing context is safe but useless: the query returns nothing and
 *       the bug is invisible. Throwing is better: it says the code forgot something.
 * </ol>
 *
 * <p><strong>WHY IT REFUSES TO RUN WITHOUT A TRANSACTION.</strong> The tenant reaches
 * Postgres through {@code set_config('app.client_id', ?, true)}, and the {@code true} means
 * <em>transaction-scoped</em> (trap #3). Outside a transaction there is nothing for that
 * setting to be scoped to, so the query would run with no tenant and return zero rows —
 * silently. A {@link TenantJdbc} therefore refuses to run unless a transaction is active.
 * That turns "forgot {@code @Transactional}" from a silent zero-row result into a loud
 * failure at the point of the mistake.
 */
public class TenantJdbc {

    /**
     * The Postgres session setting that carries the tenant id.
     */
    public static final String CLIENT_ID_SETTING = "app.client_id";

    /**
     * The Postgres session setting that carries the environment.
     */
    public static final String ENVIRONMENT_SETTING = "app.environment";

    /**
     * Matches a table reference in a FROM or INTO clause.
     *
     * <p>This is what gets qualified. The pattern is deliberately narrow — it looks for a
     * table name immediately after {@code FROM}, {@code INTO}, {@code UPDATE} or
     * {@code JOIN}, so it does not touch column names, aliases, function names or
     * subqueries.
     *
     * <p><strong>THE SECOND GROUP IS A DOTTED PATH, NOT A BARE IDENTIFIER.</strong> It has to
     * be. A pattern that captured only the first segment of {@code client.clients} would
     * capture {@code client}, see no dot, decide the reference was unqualified, and produce
     * {@code shared.client.clients} — a name that names no table, so the query fails at
     * runtime with "relation does not exist". The pattern is written so the schema prefix is
     * part of the captured name and the {@code isQualified} check sees the dot.
     */
    private static final Pattern UNQUALIFIED_TABLE = Pattern.compile(
            "\\b(FROM|JOIN|INTO|UPDATE)\\s+([a-zA-Z_][a-zA-Z0-9_]*(?:\\.[a-zA-Z_][a-zA-Z0-9_]*)*)",
            Pattern.CASE_INSENSITIVE);

    /**
     * The template bound to this schema's role.
     */
    private final JdbcTemplate jdbcTemplate;

    /**
     * The schema this instance is bound to.
     */
    private final String schema;

    public TenantJdbc(JdbcTemplate jdbcTemplate, String schema) {
        if (schema == null || schema.isBlank()) {
            throw new IllegalArgumentException(
                    "A TenantJdbc must be bound to a schema. A template with no schema cannot "
                            + "qualify anything, and an unqualified query is the failure this "
                            + "class exists to prevent.");
        }
        this.jdbcTemplate = jdbcTemplate;
        this.schema = schema;
    }

    /**
     * The schema this instance is bound to.
     */
    public String schema() {
        return schema;
    }

    /**
     * Runs a query and maps the first row.
     *
     * @param sql    the query — table names are qualified automatically
     * @param mapper the row mapper
     * @return the first row, or empty if there is none
     */
    public <T> Optional<T> queryOne(String sql, RowMapper<T> mapper) {
        requireTenantContext();
        List<T> results = jdbcTemplate.query(qualify(sql), mapper);
        return results.isEmpty() ? Optional.empty() : Optional.of(results.get(0));
    }

    /**
     * Runs a query and maps every row.
     *
     * @param sql    the query — table names are qualified automatically
     * @param mapper the row mapper
     * @return the mapped rows
     */
    public <T> List<T> queryList(String sql, RowMapper<T> mapper) {
        requireTenantContext();
        return jdbcTemplate.query(qualify(sql), mapper);
    }

    /**
     * Runs an update.
     *
     * @param sql  the statement — table names are qualified automatically
     * @param args the statement arguments
     * @return the number of rows affected
     */
    public int update(String sql, Object... args) {
        requireTenantContext();
        return jdbcTemplate.update(qualify(sql), args);
    }

    /**
     * The raw template, for the cases this class does not cover.
     *
     * <p>Every use of this is a place where the schema qualification was bypassed, so it is
     * deliberately not the method a caller reaches for by accident. Anything that needs it
     * should be a deliberate, reviewable call.
     *
     * @return the underlying template
     */
    public JdbcTemplate raw() {
        return jdbcTemplate;
    }

    /**
     * Qualifies every unqualified table reference with this instance's schema.
     *
     * <p>An already-qualified reference is left alone: {@code client.clients} stays
     * {@code client.clients}, and does not become {@code client.client.clients}.
     *
     * @param sql the query
     * @return the qualified query
     */
    String qualify(String sql) {
        Matcher matcher = UNQUALIFIED_TABLE.matcher(sql);
        StringBuilder qualified = new StringBuilder();
        while (matcher.find()) {
            String keyword = matcher.group(1);
            String table = matcher.group(2);
            String replacement = isQualified(table)
                    ? keyword + " " + table
                    : keyword + " " + schema + "." + table;
            matcher.appendReplacement(qualified, Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(qualified);
        return qualified.toString();
    }

    /**
     * Whether a table reference is already schema-qualified.
     *
     * <p>A name containing a dot is qualified. A dot inside a quoted identifier is not, but
     * that is far enough past the edge of this codebase to be worth noting rather than
     * parsing.
     */
    private boolean isQualified(String table) {
        return table.contains(".");
    }

    /**
     * Refuses to run without a tenant context and without an active transaction.
     *
     * @throws IllegalStateException if there is no tenant, or no transaction
     */
    private void requireTenantContext() {
        if (!TenantContext.isSet()) {
            throw new IllegalStateException(
                    "No TenantContext is set. A tenant-scoped query must never run without one. "
                            + "Without it the RLS policy matches no rows and the query returns "
                            + "nothing — silently, and for every tenant.");
        }
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException(
                    "No transaction is active. The tenant reaches Postgres through "
                            + "set_config('app.client_id', ?, true), and the `true` scopes it to a "
                            + "transaction. Outside one there is nothing to scope it to, so the "
                            + "query would run unscoped. Annotate the calling method with "
                            + "@Transactional.");
        }
    }
}
