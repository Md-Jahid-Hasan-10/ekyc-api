package com.ekyc.api.auth;

import java.util.Locale;

/**
 * The one rule for a staff member's email address.
 *
 * <p><strong>AN EMAIL IS ONE PERSON, IN THE WHOLE SYSTEM.</strong> A bank administrator at
 * ABC Bank and a bank administrator at Test Bank may not share an address. The reason is
 * not tidiness — it is what the login does.
 *
 * <p>The staff login resolves a user by address ALONE when the caller does not name a
 * tenant (see {@code auth.resolve_login_by_email}). With the same address at two banks,
 * that lookup matches TWO rows. The platform refuses the ambiguous result, and the bank
 * sees a login that fails with a message that explains nothing: "the credentials presented
 * are not valid." The administrator cannot tell that the address is the problem, cannot
 * tell which of their two banks it is, and cannot tell that their colleague at the other
 * bank has the same address.
 *
 * <p>So the rule is enforced at the point of creation, with a message that says what to do,
 * and in the database, so that two simultaneous requests cannot both create the user.
 *
 * <p><strong>THE NORMALISATION IS TRIM AND LOWERCASE, AND IT IS NOT A MATTER OF TASTE.</strong>
 * {@code "Admin@Bank.com"} and {@code "admin@bank.com"} are the same address, and an
 * address with a trailing space is the same address again. The database index and the
 * application check must normalise IDENTICALLY, or they will disagree — and they will
 * disagree in the worst direction: the application allows something the index forbids, and
 * the caller gets a raw unique-violation error instead of a clear message.
 *
 * <p>The migration {@code auth/V13__global_unique_staff_email.sql} indexes
 * {@code lower(btrim(email))} for exactly this reason.
 */
public final class StaffEmail {

    private StaffEmail() {
        // Not instantiable. This class is a namespace.
    }

    /**
     * The canonical form of an address: trimmed, and lowercased.
     *
     * <p><strong>THE SAME EXPRESSION THE INDEX USES.</strong> {@code lower(btrim(email))}
     * in Postgres, and {@code trim().toLowerCase()} here. If either changes, both change.
     *
     * @param email the address as it was typed; may be null
     * @return the canonical form, or null when the address is null
     */
    public static String normalise(String email) {
        if (email == null) {
            return null;
        }
        return email.trim().toLowerCase(Locale.ROOT);
    }

    /**
     * The form the address is STORED in.
     *
     * <p>The canonical form. The stored value is already normalised, so the index sees
     * exactly one value per address and no two rows can differ only by case.
     *
     * @param email the address as it was typed; may be null
     * @return the address to write, or null when the address is null
     */
    public static String forStorage(String email) {
        return normalise(email);
    }
}
