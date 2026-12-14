package com.ekyc.api.auth.model;

/**
 * What a staff user is allowed to do.
 *
 * <p><strong>THE VALUE SET IS THE DATABASE'S, NOT THIS ENUM'S.</strong> The
 * {@code auth.user_roles.role} column has a CHECK constraint that admits exactly these four
 * values, and that constraint is the enforcement point — a role that is not one of the four
 * cannot be stored at all. So this enum and the CHECK constraint are two views of the same
 * set, and a new role needs both.
 *
 * <p><strong>WHY FOUR-eyes NEEDS MAKER AND CHECKER TO BE SEPARATE.</strong> A bank may make
 * one person both a MAKER (who submits a case) and a CHECKER (who approves it). The whole
 * point of the four-eyes rule (task 4.14) is that the two are separate capabilities — a
 * person who both submits and approves the same case defeats the control entirely. A single
 * {@code role} column on the user could not express "both", which is why the roles are rows.
 *
 * @param code the value stored in the database
 */
public enum UserRole {

    /** May submit cases. */
    MAKER,

    /** May approve cases. */
    CHECKER,

    /** May administer the tenant: invite staff, publish configuration. */
    TENANT_ADMIN,

    /** May administer the platform itself. */
    PLATFORM_ADMIN;

    /**
     * The value as it is stored in the database.
     *
     * @return the wire value
     */
    public String code() {
        return name();
    }

    /**
     * The name a person is called, in English.
     *
     * <p><strong>THE CODE IS FOR THE MACHINE AND THE LABEL IS FOR THE PERSON.</strong>
     * {@code TENANT_ADMIN} is what the database stores and what the token carries; it is
     * never what a bank administrator reads on their own screen. The label is the word the
     * person recognises — "Bank Admin" — and it is what the console shows beside the bank
     * name so that a maker knows which of the bank's queues they are looking at.
     *
     * <p><strong>AND IT IS ENGLISH, NOT A TRANSLATION, BECAUSE IT IS AN IDENTIFIER.</strong>
     * The label names a role the way the console's own navigation names it, so that the
     * same word appears in the header and in the menu. A translated label would be a
     * different word in every language the console speaks, and a bank administrator
     * reading their Bangla console would not recognise the English word their colleague
     * used in a ticket.
     *
     * @return the label a person reads
     */
    public String label() {
        return switch (this) {
            case MAKER -> "Maker";
            case CHECKER -> "Checker";
            case TENANT_ADMIN -> "Bank Admin";
            case PLATFORM_ADMIN -> "Platform Admin";
        };
    }
}
