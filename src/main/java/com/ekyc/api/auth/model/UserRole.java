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
}
