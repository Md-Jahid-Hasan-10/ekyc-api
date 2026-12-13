package com.ekyc.api.client;

import com.ekyc.api.client.model.Branch;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * Reads and writes a tenant's branches.
 *
 * <p><strong>THE TENANT IS A PARAMETER ON EVERY QUERY, NOT AN INFERRED CONSTANT.</strong>
 * The table carries FORCE ROW LEVEL SECURITY with a policy that reads
 * {@code app.client_id}, so the database already refuses a cross-tenant read — but it
 * refuses it by returning ZERO ROWS, which is silent. A query that named the tenant
 * explicitly is a query that cannot be pointed at another tenant by a caller that
 * miscomputes the tenant, and the two protections are independent of each other. The
 * explicit predicate is the belt; the policy is the braces.
 *
 * <p><strong>THE CODE IS THE KEY, SO THE LOOKUP IS BY (TENANT, CODE).</strong> There is no
 * uuid to resolve: the customer's submitted branch id IS the code, and the case's
 * {@code branch_code} column holds the same string. See {@link Branch}.
 *
 * <p><strong>THIS REPOSITORY DOES NOT OPEN A TRANSACTION.</strong> The tenant scope owns
 * that, because the scope's transaction and the queries must share one connection by
 * construction. A repository that opened its own would put the write on a different
 * connection from the tenant setting, and the RLS policy would refuse the write.
 *
 * <p><strong>NOTHING IN THIS REPOSITORY READS ANOTHER SCHEMA.</strong> Every query here
 * is against {@code client.tenant_branches}, on the CLIENT pool, whose role
 * ({@code ekyc_client_app}) has no {@code USAGE} on the {@code auth} schema. The staff
 * assignments are in {@code auth}, so they are read by {@link StaffBranchRepository} on
 * the AUTH pool. A cross-schema query in here fails with "permission denied for schema
 * auth" — which is what happened, and which the unit tests could not see.
 */
@Repository
public class BranchRepository {

    /**
     * Every branch of a tenant, in the order the console shows them.
     *
     * <p>Ordered by the code, because the code is what the customer sees in the picker and
     * a list whose order changed between two reads would be a list the customer cannot
     * reason about.
     */
    private static final String SELECT_ALL = """
            SELECT code, name, name_en, district, status, created_at, updated_at
            FROM client.tenant_branches
            WHERE client_id = ?
            ORDER BY code
            """;

    /**
     * Only the tenant's OPEN branches.
     *
     * <p><strong>THIS IS THE LIST A CUSTOMER IS OFFERED, AND THE STATUS IS IN THE
     * WHERE CLAUSE.</strong> A closed branch is one the bank no longer takes customers
     * at, so it must not appear in the picker at all — not greyed out, not disabled, not
     * there.
     */
    private static final String SELECT_ACTIVE = """
            SELECT code, name, name_en, district, status, created_at, updated_at
            FROM client.tenant_branches
            WHERE client_id = ? AND status = 'ACTIVE'
            ORDER BY code
            """;

    /**
     * One branch, by its code.
     */
    private static final String SELECT_ONE = """
            SELECT code, name, name_en, district, status, created_at, updated_at
            FROM client.tenant_branches
            WHERE client_id = ? AND code = ?
            """;

    /**
     * The branch's current state, for the audit trail's old value.
     */
    private static final String SELECT_STATE = """
            SELECT status, name, name_en, district
            FROM client.tenant_branches
            WHERE client_id = ? AND code = ?
            """;

    private final JdbcTemplate clientJdbcTemplate;

    public BranchRepository(
            @org.springframework.beans.factory.annotation.Qualifier("clientJdbcTemplate")
            JdbcTemplate clientJdbcTemplate) {
        this.clientJdbcTemplate = clientJdbcTemplate;
    }

    /**
     * Every branch of a tenant, open or closed.
     *
     * @param clientId the tenant
     * @return the tenant's branches, ordered by code
     */
    public List<Branch> findAll(UUID clientId) {
        List<Branch> branches = new ArrayList<>();
        clientJdbcTemplate.query(SELECT_ALL, resultSet -> {
            branches.add(read(resultSet));
        }, clientId);
        return branches;
    }

    /**
     * The tenant's OPEN branches — the ones a customer may choose.
     *
     * @param clientId the tenant
     * @return the open branches, ordered by code
     */
    public List<Branch> findActive(UUID clientId) {
        List<Branch> branches = new ArrayList<>();
        clientJdbcTemplate.query(SELECT_ACTIVE, resultSet -> {
            branches.add(read(resultSet));
        }, clientId);
        return branches;
    }

    /**
     * One branch, by its code.
     *
     * @param clientId the tenant
     * @param code     the branch's code
     * @return the branch, or empty when this tenant has no such branch
     */
    public Optional<Branch> findByCode(UUID clientId, String code) {
        List<Branch> found = new ArrayList<>();
        clientJdbcTemplate.query(SELECT_ONE, resultSet -> {
            found.add(read(resultSet));
        }, clientId, code);
        return found.stream().findFirst();
    }

    /**
     * One branch's state, for the audit trail's old value.
     *
     * <p>Separate from {@link #findByCode} because the audit trail wants the VALUES, not
     * the whole row — and because it wants them even for a branch that is being closed,
     * whose row still exists.
     *
     * @param clientId the tenant
     * @param code     the branch's code
     * @return the branch's state, or empty
     */
    public Optional<BranchState> findState(UUID clientId, String code) {
        List<BranchState> found = new ArrayList<>();
        clientJdbcTemplate.query(SELECT_STATE, resultSet -> {
            found.add(new BranchState(
                    resultSet.getString("status"),
                    resultSet.getString("name"),
                    resultSet.getString("name_en"),
                    resultSet.getString("district")));
        }, clientId, code);
        return found.stream().findFirst();
    }

    /**
     * Writes a branch, creating it or replacing what was there.
     *
     * <p><strong>THE INSERT IS AN UPSERT, AND THE CONFLICT TARGET IS THE KEY.</strong>
     * The key is {@code (client_id, code)}, so the upsert replaces the tenant's own branch
     * of that code and cannot touch another tenant's — a bank whose branch code happens to
     * match another bank's updates its own row and nothing else.
     *
     * @param clientId the tenant
     * @param branch   the branch to write
     * @return the branch as it is now stored
     */
    public Branch save(UUID clientId, Branch branch) {
        clientJdbcTemplate.update("""
                INSERT INTO client.tenant_branches
                    (client_id, code, name, name_en, district, status, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (client_id, code) DO UPDATE SET
                    name = EXCLUDED.name,
                    name_en = EXCLUDED.name_en,
                    district = EXCLUDED.district,
                    status = EXCLUDED.status,
                    updated_at = EXCLUDED.updated_at
                """,
                clientId,
                branch.code(),
                branch.name(),
                branch.nameEn(),
                branch.district(),
                branch.status(),
                Timestamp.from(branch.createdAt()),
                Timestamp.from(branch.updatedAt()));

        return findByCode(clientId, branch.code()).orElseThrow();
    }

    /**
     * Sets a branch's status.
     *
     * <p>A separate statement rather than a general save, because CLOSING a branch is a
     * different operation from renaming one: it changes whether the branch may be chosen,
     * and it must not be possible to close a branch by editing its name.
     *
     * @param clientId the tenant
     * @param code     the branch's code
     * @param status   the new status
     * @param when     the moment of the change
     * @return how many rows were changed — zero when there is no such branch
     */
    public int setStatus(UUID clientId, String code, String status, Instant when) {
        return clientJdbcTemplate.update("""
                UPDATE client.tenant_branches
                SET status = ?, updated_at = ?
                WHERE client_id = ? AND code = ?
                """,
                status, Timestamp.from(when), clientId, code);
    }

    /**
     * Reads a row into a branch.
     */
    private Branch read(java.sql.ResultSet resultSet) throws java.sql.SQLException {
        Timestamp createdAt = resultSet.getTimestamp("created_at");
        Timestamp updatedAt = resultSet.getTimestamp("updated_at");
        return new Branch(
                resultSet.getString("code"),
                resultSet.getString("name"),
                resultSet.getString("name_en"),
                resultSet.getString("district"),
                resultSet.getString("status"),
                createdAt == null ? null : createdAt.toInstant(),
                updatedAt == null ? null : updatedAt.toInstant());
    }

    /**
     * A branch's state — the values the audit trail carries as the old value.
     *
     * @param status   ACTIVE or INACTIVE
     * @param name     the branch's name
     * @param nameEn   the branch's English name, or null
     * @param district the district, or null
     */
    public record BranchState(String status, String name, String nameEn, String district) {

        /**
         * Renders the state as the trail carries it.
         *
         * @return the rendered state
         */
        public String render() {
            return String.join("|",
                    status == null ? "" : status,
                    name == null ? "" : name,
                    nameEn == null ? "" : nameEn,
                    district == null ? "" : district);
        }
    }
}
