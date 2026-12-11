package com.ekyc.api.risk;

/**
 * ONE ROW OF THE BREAKDOWN — what one factor contributed to the score.
 *
 * <p><strong>THE ROW IS THE REVIEWER'S EXPLANATION.</strong> A reviewer looking at a HIGH
 * case is entitled to ask "why", and the answer is these rows: which factor, what the
 * customer answered, what that answer is worth, how much the factor counts, and what the
 * two made together.
 *
 * <p><strong>AND IT SAYS WHEN A FACTOR WAS NOT ANSWERED.</strong> The {@code missing} flag
 * is what lets the console show "Not collected" rather than a blank cell, so a reviewer
 * can tell the difference between "this customer told us they are a student" and "we never
 * asked".
 */
public record RiskBreakdownRow(
        String factorCode,
        String factorLabel,
        String customerValue,
        String valueCode,
        double points,
        double weight,
        double subtotal,
        boolean missing) {
}
