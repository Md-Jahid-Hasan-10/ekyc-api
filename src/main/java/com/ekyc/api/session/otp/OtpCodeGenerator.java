package com.ekyc.api.session.otp;

import java.security.SecureRandom;
import org.springframework.stereotype.Component;

/**
 * Generates the numeric code a customer types.
 *
 * <p><strong>WHY THE CODE IS GENERATED FROM A {@link SecureRandom} AND NOT
 * {@code Math.random()}.</strong> The code IS the credential for the contact verification,
 * and the whole value of the step rests on the code being unguessable. {@code
 * Math.random()} is a linear congruential generator whose output is reproducible from a
 * handful of observed values — so an attacker who watched three codes could predict the
 * fourth, and the enumeration guard would be irrelevant because the codes could simply be
 * guessed.
 *
 * <p><strong>WHY THE CODE IS GENERATED UNIFORMLY OVER THE DIGITS, NOT BY REJECTION
 * SAMPLING.</strong> The obvious implementation — pick a random integer, and retry if it
 * starts with a zero — rejects exactly the codes that begin with {@code 0}, and so makes
 * the remaining codes measurably more likely. {@code 000000} to {@code 099999} would be
 * three times as likely as the rest. The generator here draws each digit independently
 * from a uniform range, so every one of the million codes is equally likely.
 *
 * <p><strong>WHY THE CODE IS SIX DIGITS AND NOT LONGER.</strong> The code is typed by a
 * customer on a phone, usually once, in a journey that has to feel quick. Six digits is
 * the universal convention, and the attempt budget of five is what makes it safe: a
 * million possibilities with five guesses is a five-in-a-million chance. Lengthening the
 * code would make it harder to type, and the budget already does the work.
 */
@Component
public class OtpCodeGenerator {

    /**
     * The ten digits a code is made of.
     */
    private static final char[] DIGITS = "0123456789".toCharArray();

    private final SecureRandom random = new SecureRandom();

    /**
     * Generates a code.
     *
     * @param digits how many digits the code has
     * @return the code
     */
    public String generate(int digits) {
        if (digits < 1) {
            throw new IllegalArgumentException(
                    "A code must have at least one digit, was asked for: " + digits);
        }
        char[] code = new char[digits];
        for (int i = 0; i < digits; i++) {
            code[i] = DIGITS[random.nextInt(DIGITS.length)];
        }
        return new String(code);
    }
}
