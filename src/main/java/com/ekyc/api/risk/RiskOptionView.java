package com.ekyc.api.risk;

import java.util.List;

/**
 * ONE FACTOR'S OPTIONS, AS THE CONSOLE SHOWS THEM.
 *
 * <p><strong>THIS IS THE TENANT'S OWN LIST, AND IT IS THE ADMINISTRATOR'S VIEW OF IT.</strong>
 * It carries the points, because the administrator is the one who sets them. The
 * CUSTOMER's view of the same list carries no points at all — see
 * {@link RiskOptionCatalog}.
 *
 * @param factorCode the factor's code
 * @param factorLabel the factor's label
 * @param options    the factor's options
 */
public record RiskOptionView(
        String factorCode,
        String factorLabel,
        List<Option> options) {

    /**
     * Creates a view.
     *
     * @param factorCode  the factor's code
     * @param factorLabel the factor's label
     * @param options     the options
     */
    public RiskOptionView {
        options = options == null ? List.of() : List.copyOf(options);
    }

    /**
     * ONE OPTION, AS THE CONSOLE SHOWS IT.
     *
     * @param code     the option's code
     * @param label    the option's label
     * @param points   what the option is worth
     * @param position where the option sits in the list
     * @param active   whether the option is still offered
     */
    public record Option(
            String code,
            String label,
            double points,
            int position,
            boolean active) {
    }
}
