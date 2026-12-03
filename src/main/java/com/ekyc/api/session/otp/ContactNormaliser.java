package com.ekyc.api.session.otp;

import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Normalises and validates a customer's contact detail.
 *
 * <p><strong>WHY NORMALISATION HAPPENS BEFORE THE HASH, NOT AFTER.</strong> The
 * normalised form is what gets hashed, what gets encrypted, and what the sender is
 * given. There is one form of a contact inside the platform, and the form is decided
 * BEFORE the hash is computed — so two spellings that the platform considers the same
 * contact produce the same hash, and two spellings it considers different produce
 * different hashes.
 *
 * <p>Without this, a customer who typed their address with different capitalisation on
 * their second attempt would be a different contact to the platform — and would be told
 * "this email is already registered", which is exactly the enumeration the guard exists
 * to prevent.
 *
 * <p><strong>WHY THE DOMAIN IS LOWERCASED.</strong> The domain is case-INSENSITIVE by
 * RFC 5321, and every provider agrees. {@code Rahim@EXAMPLE.com} and
 * {@code Rahim@example.com} are one mailbox, so they are one contact.
 *
 * <p><strong>WHY THE LOCAL PART IS NOT LOWERCASED.</strong> RFC 5321 says the local part
 * is case-SENSITIVE, and a strict provider treats two spellings as distinct mailboxes.
 * Folding it would merge them, and the platform does not know which provider the
 * customer uses — so {@code Rahim@example.com} and {@code rahim@example.com} are
 * DIFFERENT contacts here.
 *
 * <p><strong>THIS IS A DELIBERATE CHOICE AGAINST A SIMPLER RULE, AND THE REASONING
 * MATTERS.</strong> The simpler rule would be "lowercase the whole address", which is
 * what most systems do and what most providers would not object to. The platform does
 * not do it because its job is to PROVE that a customer owns an address, not to guess
 * what a provider will do with it. Merging two mailboxes at a strict provider means a
 * code goes to the wrong mailbox — and the customer can never complete the step.
 *
 * <p>The cost is that a customer whose provider is case-INSENSITIVE in the local part
 * can end up with two contacts. That cost is paid by the customer, not by the platform's
 * security, and the platform's own enumeration guard is unaffected: the guard never asks
 * whether a contact is known, so the number of contacts a customer has is not something
 * the guard can leak.
 *
 * <p><strong>WHY THE PHONE IS NORMALISED TO ITS DIGITS.</strong> A customer types
 * {@code +8801712345678}. Another types {@code 01712345678}. Another types
 * {@code 0171 234 5678}. These are one number, and the hash has to agree, or the
 * customer's second attempt to send a code to their own phone would be a different
 * contact.
 *
 * <p>The digits are kept as typed — including a leading country code — because the
 * platform does not know the customer's country, and guessing one would silently
 * misroute codes to the wrong country. The digits are normalised, not the country.
 */
public final class ContactNormaliser {

    /**
     * Everything that is not a digit in a phone number.
     */
    private static final Pattern NON_DIGITS = Pattern.compile("\\D");

    /**
     * The shortest plausible phone number, in digits.
     *
     * <p>Bangladesh's is ten. This is deliberately lower — the platform serves a
     * jurisdiction but does not enforce its numbering plan, because a bank may onboard
     * a customer who is abroad.
     */
    private static final int MIN_PHONE_DIGITS = 7;

    /**
     * The longest plausible phone number, in digits.
     *
     * <p>Fifteen is the E.164 maximum. A number longer than that is not a phone number.
     */
    private static final int MAX_PHONE_DIGITS = 15;

    /**
     * The shape of a plausible email address.
     *
     * <p><strong>THIS IS A SANITY CHECK, NOT A VALIDATOR.</strong> The RFC's grammar for
     * an address is enormous and no implementation gets it right. What this catches is the
     * set of addresses that are certainly wrong — no {@code @}, no domain, no local part,
     * a space in the middle — so the platform refuses them with a 422 rather than sending
     * a code to nowhere.
     *
     * <p>What it deliberately does NOT catch is an address that is well-formed and does
     * not exist. Only the customer can prove that, which is what the OTP step is for.
     */
    private static final Pattern PLAUSIBLE_EMAIL = Pattern.compile(
            "^[^@\\s]{1,64}@[^@\\s.]+(\\.[^@\\s.]+)+$");

    /**
     * Not instantiable.
     */
    private ContactNormaliser() {
    }

    /**
     * Normalises a phone number to its digits.
     *
     * @param phone the number as the customer typed it
     * @return the digits
     * @throws IllegalArgumentException if the number is not a plausible phone number
     */
    public static String normalisePhone(String phone) {
        if (phone == null || phone.isBlank()) {
            throw new IllegalArgumentException("A phone number is required.");
        }
        String digits = NON_DIGITS.matcher(phone.trim()).replaceAll("");
        if (digits.length() < MIN_PHONE_DIGITS || digits.length() > MAX_PHONE_DIGITS) {
            throw new IllegalArgumentException(
                    "That does not look like a phone number. It should be between "
                            + MIN_PHONE_DIGITS + " and " + MAX_PHONE_DIGITS + " digits.");
        }
        return digits;
    }

    /**
     * Normalises an email address.
     *
     * <p>The domain is lowercased; the local part is trimmed but not case-folded. See the
     * class javadoc for why.
     *
     * @param email the address as the customer typed it
     * @return the normalised address
     * @throws IllegalArgumentException if the address is not plausible
     */
    public static String normaliseEmail(String email) {
        if (email == null || email.isBlank()) {
            throw new IllegalArgumentException("An email address is required.");
        }
        String trimmed = email.trim();
        if (trimmed.length() > 254) {
            // The RFC's maximum length of an address. A longer one is not an address.
            throw new IllegalArgumentException("That email address is too long.");
        }
        if (!PLAUSIBLE_EMAIL.matcher(trimmed).matches()) {
            throw new IllegalArgumentException(
                    "That does not look like an email address.");
        }
        int at = trimmed.lastIndexOf('@');
        String local = trimmed.substring(0, at);
        String domain = trimmed.substring(at + 1).toLowerCase(Locale.ROOT);
        return local + "@" + domain;
    }

    /**
     * Masks a phone number for display.
     *
     * <p>{@code ***} plus the last four digits. The same rule the platform uses for the
     * notification log's recipient and for the bank-facing read model.
     *
     * @param phone the number, already normalised
     * @return the masked form
     */
    public static String maskPhone(String phone) {
        if (phone == null || phone.isBlank()) {
            return null;
        }
        String digits = NON_DIGITS.matcher(phone).replaceAll("");
        if (digits.length() <= 4) {
            return digits;
        }
        return "***" + digits.substring(digits.length() - 4);
    }
}
