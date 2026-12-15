package com.ekyc.api.session.duplicate;

import java.util.regex.Pattern;

/**
 * The NATIONAL form of a phone number — the form the duplicate rule compares.
 *
 * <p><strong>WHY THIS IS NOT {@link com.ekyc.api.session.otp.ContactNormaliser#normalisePhone}.
 * </strong> That normaliser is the CONTACT's identity: it decides where a code is sent,
 * and it deliberately keeps the country code because the platform does not know the
 * customer's country. Merging {@code +8801712345678} with {@code 01712345678} there would
 * send a customer's code to a number that is not theirs — the customer would be unable to
 * complete the step, and would have no way to say why.
 *
 * <p><strong>THIS IS A DIFFERENT QUESTION, AND IT HAS A DIFFERENT ANSWER.</strong> The
 * question here is "is this the same person?" — and for that question, a customer who
 * typed their number with the country code and a customer who typed it without are ONE
 * person. So the duplicate rule compares the NATIONAL form, while the send uses the form
 * as typed. Both can be true at once, and they are.
 *
 * <p><strong>AND THE RULE IS NARROW ON PURPOSE: ONLY A KNOWN COUNTRY CODE IS STRIPPED,
 * AND ONLY WHEN THE REMAINDER LOOKS LIKE A NATIONAL NUMBER.</strong> A number that does
 * not carry a country code is left exactly as it is, and a number whose remainder does not
 * start with the national trunk prefix is left alone too. So:
 *
 * <ul>
 *   <li>{@code +8801712345678} → {@code 01712345678}</li>
 *   <li>{@code 8801712345678} → {@code 01712345678}</li>
 *   <li>{@code 01712345678} → {@code 01712345678}</li>
 *   <li>{@code 0171 234 5678} → {@code 01712345678}</li>
 *   <li>{@code +14155552671} → {@code 14155552671} — NOT a Bangladeshi number, so the
 *       Bangladeshi code is not stripped from it</li>
 * </ul>
 *
 * <p><strong>THE ALTERNATIVE — A GENERIC "DROP THE FIRST COUNTRY CODE" RULE — IS
 * WRONG, AND THIS IS WHY.</strong> A customer in country A whose number happens to begin
 * with the digits of country B's code would be merged with a different customer in
 * country B. So the rule is a TABLE of known country code and trunk prefix, and a number
 * that does not match an entry is left alone.
 *
 * <p><strong>AND EVERY SPELLING OF ONE NUMBER MUST GIVE ONE NATIONAL FORM.</strong> That
 * is the whole point of the method, and it is why the trunk prefix is part of the entry
 * rather than a detail: {@code 8801712345678} and {@code 01712345678} are the same
 * person, so both must produce {@code 01712345678}. If the trunk prefix were merely
 * "does the remainder start with a zero", the first would give {@code 1712345678} and
 * the second {@code 01712345678} — two different forms for one person, and the rule
 * would not see them as one.
 */
public final class NationalPhoneNormaliser {

    /**
     * Everything that is not a digit in a phone number.
     */
    private static final Pattern NON_DIGITS = Pattern.compile("\\D");

    /**
     * The country code, and the trunk prefix its national numbers start with.
     *
     * <p><strong>WHY THE TRUNK PREFIX IS PART OF THE ENTRY.</strong> {@code +880} is
     * Bangladesh's country code, but {@code 8801712345678} is not a Bangladeshi number
     * written with the country code — it is a Bangladeshi number written with it. A
     * number that starts with {@code 880} and is NOT a national number is left alone,
     * because stripping the code from it would merge two different people.
     *
     * <p>One entry today: Bangladesh. The platform serves a jurisdiction, and this is
     * where a second jurisdiction would be added — with its own trunk prefix, and not by
     * guessing.
     */
    private static final String[] COUNTRY_CODES = {"880"};

    /**
     * The trunk prefix a Bangladeshi national number starts with, and the form the
     * national number takes once the country code is gone.
     *
     * <p><strong>IT IS {@code 0}, AND THAT IS THE WHOLE NUMBER AS THE CUSTOMER WRITES
     * IT.</strong> A Bangladeshi mobile number is written {@code 01XXXXXXXXX} — a zero,
     * then a one, then eight digits. So the national form BEGINS {@code 0}, and a
     * number whose remainder begins with a {@code 1} is brought back to the zero-prefixed
     * form.
     *
     * <p><strong>AND THE FIRST VERSION OF THIS TABLE SAID {@code 1}, WHICH WAS
     * WRONG IN THE WAY THAT MATTERS.</strong> It did not strip anything. The check asked
     * whether the remainder after the country code began with {@code 1}, and the
     * remainder of {@code 88001712345678} is {@code 01712345678} — which begins with
     * {@code 0}. So the rule declined to strip, the country code stayed in the national
     * form, and a customer who typed {@code +8801712345678} on one attempt and
     * {@code 01712345678} on another was TWO DIFFERENT PEOPLE to the one-KYC-per-bank
     * rule.
     *
     * <p>That is the exact failure the rule exists to prevent, and it was found by
     * RUNNING the rule against a real database — a unit test of the normaliser alone
     * would have been written to match the wrong answer.
     *
     * <p><strong>AND THE ZERO-PREFIXED FORM IS THE CANONICAL ONE, NOT A NORMALISED
     * EXTRA.</strong> A number that already begins {@code 0} is left as it is, and a
     * number that begins {@code 1} gains the zero. So every spelling of one number gives
     * the same national form, which is the only thing the rule compares.
     */
    private static final String[] TRUNK_PREFIXES = {"0", "1"};

    /**
     * The form a national number takes once the country code is stripped.
     *
     * <p>Bangladesh's is {@code 0} — the national number is written with a leading zero.
     */
    private static final String NATIONAL_FORM_PREFIX = "0";

    /**
     * Not instantiable.
     */
    private NationalPhoneNormaliser() {
    }

    /**
     * The national form of a phone number.
     *
     * <p><strong>IT NEVER THROWS.</strong> The caller has already validated the number —
     * this runs after the contact has been proved, on a number the platform has accepted
     * as a phone number — so a malformed input is not this method's problem. It returns
     * the digits as they are, which makes the comparison conservative: an unparseable
     * number compares equal to nothing else, so it cannot merge two people.
     *
     * @param phone the number, as the customer typed it
     * @return the national form
     */
    public static String toNationalForm(String phone) {
        if (phone == null || phone.isBlank()) {
            return "";
        }

        String digits = NON_DIGITS.matcher(phone.trim()).replaceAll("");

        for (String countryCode : COUNTRY_CODES) {
            if (!digits.startsWith(countryCode)) {
                continue;
            }

            String remainder = digits.substring(countryCode.length());

            for (String trunk : TRUNK_PREFIXES) {
                if (!remainder.startsWith(trunk)) {
                    continue;
                }

                // THE CANONICAL FORM.
                //
                // A remainder that already begins with the zero is the national form
                // itself. A remainder that begins with a one is the national form
                // written without its leading zero — which some carriers and some
                // directories do — so the zero is put back.
                //
                // Both spellings therefore give ONE national form, which is the only
                // thing the duplicate rule compares.
                if (remainder.startsWith(NATIONAL_FORM_PREFIX)) {
                    return remainder;
                }

                return NATIONAL_FORM_PREFIX + remainder;
            }
        }

        return digits;
    }
}
