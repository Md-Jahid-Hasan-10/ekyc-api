package com.ekyc.api.session.resume;

import java.sql.Array;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * The banks' display names, for the customer who may choose between two of them.
 *
 * <p><strong>WHY THIS CLASS EXISTS IN THE RESUME PACKAGE AND NOT IN THE CLIENT PACKAGE.</strong>
 * The names live in {@code client.clients}, on the CLIENT pool, and the client's own
 * {@code TenantInfoService} reads its tenant's row inside a tenant scope — which is the right
 * shape for STAFF reading their own bank. This is a CUSTOMER reading the names of banks they
 * have an application with, and the customer is not staff, is not in a tenant, and does not
 * have a tenant scope. So the read is a different thing with a different door, and it lives
 * with the code that needs it.
 *
 * <p><strong>THE DOOR IS ONE FUNCTION WIDE.</strong> The session role holds no SELECT on any
 * table in the {@code client} schema. It holds USAGE on the schema — so it can resolve a name
 * in it — and EXECUTE on {@code client.get_client_names(uuid[])}, which returns an id and a
 * name and nothing else. It cannot read a bank's status, its contact address, its
 * configuration, or its list of tenants.
 *
 * <p><strong>AND THE CALLER'S OWN LIST IS THE WHOLE OF ITS AUTHORITY.</strong> The ids passed
 * here are the tenant ids the phone number resolved to — ids the caller had already
 * discovered. A caller that names no ids gets no names. So this repository cannot be used to
 * walk the platform's tenant list, and it cannot be used to learn a bank's name for a bank the
 * customer has nothing in.
 */
@Repository
public class ResumeClientNamesRepository {

    /**
     * The name lookup — a call to the SECURITY DEFINER function, NOT a query on the table.
     *
     * <p><strong>WHY A FUNCTION AND NOT A SELECT.</strong> {@code client.clients} carries
     * FORCE ROW LEVEL SECURITY keyed on {@code app.client_id}. The session pool's connection
     * has no tenant set at this point — the phone number is what resolves to a tenant, not
     * the other way round — so a direct read would match the policy against no tenant and
     * return ZERO ROWS SILENTLY. No error, no rows, and a choice list that looks exactly like
     * "this number has nothing in". The function runs as its owner, so the policy does not
     * apply to it.
     */
    private static final String CLIENT_NAMES_SQL = """
            SELECT id, name
            FROM client.get_client_names(?::uuid[])
            """;

    private final JdbcTemplate sessionJdbcTemplate;

    public ResumeClientNamesRepository(
            @Qualifier("sessionJdbcTemplate") JdbcTemplate sessionJdbcTemplate) {
        this.sessionJdbcTemplate = sessionJdbcTemplate;
    }

    /**
     * The display names of the banks named, and of no others.
     *
     * <p><strong>A BANK THAT IS NOT NAMED IS NOT ANSWERED FOR.</strong> The function takes
     * the ids and answers only for those, so a bank the customer has nothing in never
     * appears — not because it was filtered out afterwards, but because it was never asked
     * about.
     *
     * @param clientIds the tenants to name
     * @return the names, keyed by tenant; a tenant the function did not answer for is absent
     */
    public Map<UUID, String> namesFor(List<UUID> clientIds) {
        if (clientIds == null || clientIds.isEmpty()) {
            return Map.of();
        }

        List<ClientName> rows;
        Array ids = uuidArray(clientIds);

        try {
            rows = sessionJdbcTemplate.query(CLIENT_NAMES_SQL,
                    (resultSet, rowNum) -> new ClientName(
                            resultSet.getObject("id", UUID.class),
                            resultSet.getString("name")),
                    new Object[] { ids });
        } finally {
            // THE ARRAY IS FREED, WHATEVER HAPPENED.
            //
            // A PostgreSQL array is a server-side object, and a connection that never
            // frees them leaks one per call — and this call happens on a customer's
            // resume, which is a path a bank sends a lot of traffic down.
            freeQuietly(ids);
        }

        Map<UUID, String> names = new LinkedHashMap<>();

        for (ClientName row : rows) {
            if (row.name() != null && !row.name().isBlank()) {
                names.put(row.id(), row.name());
            }
        }

        return names;
    }

    /**
     * Frees an array, and does not complain if it cannot.
     *
     * <p><strong>A FAILED FREE IS NOT A FAILED READ.</strong> The names have already been
     * read by the time this runs, so a failure here is a leak to be logged rather than an
     * error to be thrown at a customer who did nothing wrong.
     *
     * @param ids the array to free
     */
    private void freeQuietly(Array ids) {
        if (ids == null) {
            return;
        }

        try {
            ids.free();
        } catch (SQLException exception) {
            org.slf4j.LoggerFactory.getLogger(ResumeClientNamesRepository.class)
                    .warn("A tenant-id array could not be freed.", exception);
        }
    }

    /**
     * The ids as ONE PostgreSQL array value.
     *
     * <p><strong>THE ARRAY IS ONE PARAMETER, NOT SEVERAL.</strong> The function takes a
     * {@code uuid[]}, so the ids are handed to the driver as a single array value. Spreading
     * them as individual parameters — {@code toArray(new UUID[0])} — makes the driver bind
     * each id on its own, and it fails with "The column index is out of range: 2, number of
     * columns: 1". That failure is worth naming here, because it reads like a broken
     * function when it is a broken binding.
     *
     * <p><strong>AND THE ARRAY IS FREE'D.</strong> A PostgreSQL array is a server-side
     * object, and a connection that never frees them leaks one per call — and this call
     * happens on a customer's resume, which is a path a bank sends a lot of traffic down.
     *
     * @param clientIds the ids
     * @return the array value, to be freed by the caller
     */
    private Array uuidArray(List<UUID> clientIds) {
        try (Connection connection = sessionJdbcTemplate.getDataSource().getConnection()) {
            return connection.createArrayOf("uuid", clientIds.toArray());
        } catch (SQLException exception) {
            throw new IllegalStateException("The tenant ids could not be built as an array.",
                    exception);
        }
    }

    /**
     * A bank's id and its display name.
     *
     * @param id   the tenant
     * @param name the bank's display name
     */
    private record ClientName(UUID id, String name) {
    }
}
