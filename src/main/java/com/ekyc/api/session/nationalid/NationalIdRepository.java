package com.ekyc.api.session.nationalid;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * Reads and writes the national ID index.
 *
 * <p><strong>EVERY STATEMENT HERE RUNS INSIDE THE TENANT SCOPE.</strong> The tenant is
 * known before the identity is indexed — the check happens inside a tenant's journey, after
 * the customer's identity has been captured — so there is no pre-tenant-scoped lookup to
 * make, and the table's RLS policy is enforced the ordinary way.
 *
 * <p><strong>THE CANONICAL ROW IS UNIQUE, AND THE DUPLICATES ARE NOT.</strong> V18's
 * partial unique index constrains only the rows that are NOT flagged, so the first sighting
 * of an identity is the canonical row and every later sighting is a recorded, flagged
 * duplicate. The index is what makes "one canonical row per (tenant, identity)" a fact
 * about the database rather than a fact about the application's discipline — two concurrent
 * submissions of the same identity cannot both write a canonical row.
 */
@Repository
public class NationalIdRepository {

    /**
     * The insert of an identity sighting.
     *
     * <p><strong>THE CONFLICT IS HANDLED IN THE STATEMENT, AND IT IS A FLAG, NOT A
     * REFUSAL.</strong> {@code DO NOTHING} means the second sighting of an identity does
     * not raise — which is the whole point of R17. A refusal would be a hard block, and a
     * hard block over a typo is a legitimate customer turned away by a machine.
     *
     * <p>But {@code DO NOTHING} also means the caller learns nothing from this statement
     * alone. So the insert is followed by a read that says what the table now holds, and
     * the caller writes the flagged duplicate as a SECOND row. The duplicate is a row of
     * its own — a reviewer needs to see that three journeys claimed the same identity, and
     * that fact is only visible if all three are recorded.
     */
    private static final String INSERT_SIGHTING_SQL = """
            INSERT INTO session.national_id_index
                (client_id, national_id_hash, session_id, flagged, created_at)
            VALUES (?, ?, ?, ?, now())
            ON CONFLICT (client_id, national_id_hash) WHERE flagged = false
                DO NOTHING
            RETURNING id
            """;

    /**
     * The lookup for the canonical row of an identity.
     *
     * <p>MUST run inside the tenant scope.
     *
     * @param clientId        the tenant
     * @param nationalIdHash  the identity's hash
     * @return the canonical row, or empty if the tenant has never seen this identity
     */
    public Optional<CanonicalRow> findCanonical(UUID clientId, String nationalIdHash) {
        List<CanonicalRow> rows = sessionJdbcTemplate.query("""
                SELECT id, session_id, created_at
                FROM session.national_id_index
                WHERE client_id = ? AND national_id_hash = ? AND flagged = false
                LIMIT 1
                """,
                (resultSet, rowNum) -> new CanonicalRow(
                        resultSet.getObject("id", UUID.class),
                        resultSet.getObject("session_id", UUID.class),
                        resultSet.getTimestamp("created_at").toInstant()),
                clientId, nationalIdHash);
        return rows.stream().findFirst();
    }

    /**
     * Records a DUPLICATE sighting — a flagged row of its own.
     *
     * <p><strong>THIS IS THE R17 BEHAVIOUR, AND IT IS A ROW.</strong> The duplicate is
     * recorded rather than refused, so a reviewer can see it, and it is FLAGGED rather than
     * silent, so the reviewer knows to look.
     *
     * <p>MUST run inside the tenant scope.
     *
     * @param clientId       the tenant
     * @param nationalIdHash the identity's hash
     * @param sessionId      the session that captured this sighting, or null
     * @return the duplicate row's id
     */
    public UUID insertDuplicate(UUID clientId, String nationalIdHash, UUID sessionId) {
        UUID id = sessionJdbcTemplate.queryForObject("""
                INSERT INTO session.national_id_index
                    (client_id, national_id_hash, session_id, flagged, created_at)
                VALUES (?, ?, ?, true, now())
                RETURNING id
                """,
                UUID.class,
                clientId, nationalIdHash, sessionId);

        if (id == null) {
            throw new IllegalStateException("The duplicate national ID was not recorded.");
        }
        return id;
    }

    /**
     * The insert of an identity sighting.
     *
     * <p>MUST run inside the tenant scope.
     *
     * @param clientId       the tenant
     * @param nationalIdHash the identity's hash
     * @param sessionId      the session that captured this sighting, or null
     * @return the new canonical row's id, or empty if the tenant already holds a canonical
     *         row for this identity
     */
    public Optional<UUID> insertCanonical(UUID clientId, String nationalIdHash, UUID sessionId) {
        List<UUID> ids = sessionJdbcTemplate.query(INSERT_SIGHTING_SQL,
                (resultSet, rowNum) -> resultSet.getObject("id", UUID.class),
                clientId, nationalIdHash, sessionId, false);
        return ids.stream().findFirst();
    }

    private final JdbcTemplate sessionJdbcTemplate;

    public NationalIdRepository(@Qualifier("sessionJdbcTemplate") JdbcTemplate sessionJdbcTemplate) {
        this.sessionJdbcTemplate = sessionJdbcTemplate;
    }

    /**
     * The canonical row of an identity — the first sighting.
     *
     * @param id        the row's id
     * @param sessionId the session that captured it, or null
     * @param createdAt when it was captured
     */
    public record CanonicalRow(UUID id, UUID sessionId, java.time.Instant createdAt) {
    }
}
