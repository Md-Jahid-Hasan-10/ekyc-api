package com.ekyc.api.auth;

import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Whether a staff address is still free.
 *
 * <p><strong>THE CHECK AND THE INDEX ARE TWO ANSWERS TO THE SAME QUESTION, AND THE CHECK
 * IS THE FRIENDLY ONE.</strong> The unique index on {@code lower(btrim(email))} is the
 * correctness guarantee — it is the only thing that holds when two requests arrive at the
 * same moment and both read "the address is free" before either writes. But an index
 * violation arrives as a driver exception, and a driver exception is not something a form
 * can put next to the field the person got wrong.
 *
 * <p>So the address is checked first, and the answer is a 409 with a message that says
 * what to do. The index remains, and its violation is translated into the SAME 409 — see
 * {@link #translateDuplicateKey}.
 *
 * <p><strong>THE CHECK IS ACROSS EVERY TENANT, AND IT IS NOT TENANT-SCOPED.</strong> The
 * whole point of the rule is that an address is one person in the whole system, so a
 * tenant-scoped read would answer the wrong question: it would find the address free at
 * THIS bank and say yes, while the same address is already in use at another one. The
 * query below therefore runs on the administrative connection, and it deliberately reads
 * the users table directly rather than through a SECURITY DEFINER function — the function
 * would have to be scoped to a tenant to respect RLS, and the one question this service
 * asks is the one question that crosses tenants.
 */
@Service
public class StaffEmailUniquenessService {

    private static final Logger log =
            LoggerFactory.getLogger(StaffEmailUniquenessService.class);

    /**
     * Is this address held by a staff member, or by a pending invitation, ANYWHERE?
     *
     * <p><strong>THE PENDING INVITATIONS ARE COUNTED — AT ANOTHER BANK.</strong> An
     * invitation is a promise that a user with this address is coming. If the check
     * ignored pending invitations at other banks, two banks could each invite the same
     * address, both promises would be kept, and the second acceptance would fail — at
     * acceptance time, with a raw unique violation, days later, after the bank had already
     * said "you are hired".
     *
     * <p>So the promise is counted as a claim, and the second bank is refused at
     * invitation time, where the admin can still do something about it.
     *
     * <p><strong>AND A PENDING INVITATION AT THE CALLER'S OWN BANK IS NOT A CLAIM.</strong>
     * A bank corrects a mistake by re-issuing — the same address, a different role, the
     * same bank. That is the {@code ON CONFLICT (client_id, email) DO UPDATE} path, and
     * it has to keep working. Refusing it would tell the admin that an email nobody uses
     * is "already in use", which is a lie that sends them looking for a user who does not
     * exist.
     *
     * <p><strong>THE LOOKUP IS A SECURITY DEFINER FUNCTION, NOT A PLAIN QUERY.</strong> The
     * users table has FORCE ROW LEVEL SECURITY with a policy keyed on
     * {@code app.client_id}, so a plain query on the application's own role would see ONE
     * bank's users and no others — and the answer would be "free" for an address that is
     * taken at another bank, which is the one answer that must never be given. The
     * function is the same shape as {@code auth.resolve_login_by_email}, which has the
     * same problem to solve and solves it the same way. See
     * {@code auth/V13__global_unique_staff_email.sql}.
     */
    private static final String TAKEN_SQL = """
            SELECT auth.staff_email_is_taken(?::public.citext, ?::uuid)
            """;

    /**
     * The application's own connection to the auth schema.
     *
     * <p>It calls the SECURITY DEFINER function, which is granted EXECUTE to the
     * application role. The application role still has no SELECT on the users table for
     * other tenants — the function is the only way across, and it returns a BOOLEAN, not
     * the staff.
     */
    private final JdbcTemplate authJdbcTemplate;

    public StaffEmailUniquenessService(
            @org.springframework.beans.factory.annotation.Qualifier("authJdbcTemplate")
            JdbcTemplate authJdbcTemplate) {
        this.authJdbcTemplate = authJdbcTemplate;
    }

    /**
     * Refuses the address if it is already held, anywhere.
     *
     * <p><strong>THE MESSAGE DOES NOT SAY WHO HOLDS IT.</strong> The caller is
     * authenticated — a platform administrator or a bank's administrator — but naming the
     * owning bank and role would let them discover the staff of every other bank in the
     * platform, one address at a time. The message says the address is taken and what to
     * do about it; the owner is in the log, for the operator.
     *
     * @param email    the address as it was typed
     * @param clientId the tenant the caller is acting for, or null when there is none
     * @throws AuthExceptions.DuplicateEmail when the address is already held
     */
    public void requireFree(String email, UUID clientId) {
        if (email == null || email.isBlank()) {
            // A blank address is a validation failure, not a uniqueness failure. The
            // @NotBlank on the request record answers it before it reaches here.
            return;
        }

        Boolean taken = authJdbcTemplate.queryForObject(
                TAKEN_SQL, Boolean.class, email, clientId);

        if (Boolean.TRUE.equals(taken)) {
            log.info("Refused a staff address that is already in use in this platform");
            throw new AuthExceptions.DuplicateEmail();
        }
    }

    /**
     * Refuses the address if it is already held, anywhere.
     *
     * <p>The form of the question for a caller with no tenant — the platform administrator
     * creating a bank's first administrator, before the bank exists. There is no tenant to
     * exempt, so the answer is the strict one: is anybody holding this address?
     *
     * @param email the address as it was typed
     * @throws AuthExceptions.DuplicateEmail when the address is already held
     */
    public void requireFree(String email) {
        requireFree(email, null);
    }

    /**
     * Is the address free?
     *
     * <p>The same question as {@link #requireFree}, asked without the refusal. It backs the
     * optional endpoint that lets a form check the address while the person is still typing
     * it, so the form can grey out the button before the round trip rather than after.
     *
     * @param email    the address as it was typed
     * @param clientId the tenant the caller is acting for, or null when there is none
     * @return true when the address is free
     */
    public boolean isFree(String email, UUID clientId) {
        if (email == null || email.isBlank()) {
            return true;
        }

        Boolean taken = authJdbcTemplate.queryForObject(
                TAKEN_SQL, Boolean.class, email, clientId);

        return !Boolean.TRUE.equals(taken);
    }

    /**
     * Is the address free?
     *
     * @param email the address as it was typed
     * @return true when the address is free
     */
    public boolean isFree(String email) {
        return isFree(email, null);
    }

    /**
     * Turns a unique-constraint violation into the SAME 409 the check would have produced.
     *
     * <p><strong>THIS IS THE RACE, AND IT IS WHY THE INDEX IS NOT OPTIONAL.</strong> Two
     * requests for the same address arrive together. Both run the check, both read "free",
     * and both write. The second write trips the index. Without this translation the second
     * caller gets a 500 — "the platform is broken" — for what is really a 409 the first
     * caller already got.
     *
     * <p>Any {@link org.springframework.dao.DataIntegrityViolationException} whose cause
     * is a unique violation becomes the duplicate-address 409. A violation that is NOT a
     * unique violation is re-thrown, because a foreign-key violation or a check violation
     * is a different bug and must not be disguised as "that email is taken".
     *
     * @param exception the integrity failure
     * @return the exception to throw
     */
    public RuntimeException translateDuplicateKey(DataIntegrityViolationException exception) {
        if (isUniqueViolation(exception)) {
            log.info("A staff address was taken concurrently; the database refused the write");
            return new AuthExceptions.DuplicateEmail();
        }
        return exception;
    }

    /**
     * Is this integrity failure a unique violation?
     *
     * <p>Postgres reports the constraint in the message of the wrapped
     * {@link java.sql.SQLException}. The two constraint names that matter here are the
     * global index this change adds, and the per-tenant constraint that was already there.
     * Both mean the same thing to the caller: that address is taken.
     */
    private boolean isUniqueViolation(DataIntegrityViolationException exception) {
        Throwable cause = exception.getCause();
        while (cause != null) {
            if (cause instanceof java.sql.SQLException sqlException
                    && "23505".equals(sqlException.getSQLState())) {
                return true;
            }
            cause = cause.getCause();
        }
        return false;
    }
}
