package com.ekyc.api.common;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The API's per-schema datasource declarations.
 *
 * <p><strong>One database, one role per schema.</strong> The API owns four capability schemas
 * ({@code auth}, {@code client}, {@code session}, {@code workflow}) and owns {@code shared} as
 * {@code ekyc_shared_owner}, so its Flyway can run the outbox migrations (decision D39). Each
 * has its OWN Postgres role, and the role is what enforces the boundary — the API has no grant
 * on {@code document}, {@code ocr}, {@code face}, {@code screening}, {@code risk},
 * {@code notification}, {@code webhook}, {@code audit} or {@code branch}, so a query there fails
 * with {@code permission denied for schema}. That failure is the architecture working, not a bug.
 *
 * <p><strong>Why one DataSource per schema rather than one for all five.</strong> A single
 * DataSource can only connect as one role. The API needs five different roles. So the API
 * declares five DataSources, and each piece of code is handed the one that matches its schema.
 * A component that needs the {@code client} schema receives the {@code client} DataSource and
 * physically cannot reach {@code auth}.
 *
 * <p><strong>Two pools per schema.</strong> The migrations are the only DDL the API ever runs,
 * and they must run with enough privilege to create a table and its RLS policy. The
 * application roles deliberately have no DDL rights — and the {@code shared} role must not be
 * able to {@code DROP TABLE shared.outbox}, because that would silently destroy the audit trail
 * and every pending event (decision D39). So the migrations run as the schema <em>owner</em>,
 * while the application connects as the restricted role.
 *
 * <p><strong>Why the {@code shared} username is not the convention.</strong> Every other schema
 * follows {@code ekyc_<schema>_app}. {@code shared} does not, because it has two roles
 * (decision D39): {@code ekyc_shared_owner} owns it and is used for DDL, and
 * {@code ekyc_shared_app} is the restricted writer. The owner is the default here because the
 * API runs the outbox migrations against it.
 */
@ConfigurationProperties(prefix = "ekyc.datasources")
public class SchemaDataSourceProperties {

    /**
     * The schemas the API owns, in the order the datasources are created.
     *
     * <p>These are the API's four capability schemas plus {@code shared}. The API's half of
     * the platform.
     *
     * <p><strong>AND {@code record}, WHICH IS NOT A SCHEMA.</strong> The sixth entry is the
     * merged-records reader (task 9.8). It is a ROLE, not a schema: {@code ekyc_record_view}
     * is granted USAGE on {@code session} and {@code workflow} and SELECT on two tables, and
     * it is the only thing that may read {@code workflow.kyc_record_view}. It appears in
     * this list because a pool is what a role needs, and because a pool that is not built
     * here would have to be built somewhere else — and a second place that builds a pool is
     * a second place that can get it wrong.
     *
     * <p>Its {@code currentSchema} is {@code workflow}, because that is where the merged
     * view lives. It is a convenience, not the boundary — the boundary is the role's grants.
     */
    public static final List<String> API_SCHEMAS = List.of(
            "auth",
            "client",
            "session",
            "workflow",
            "shared",
            "record");

    /**
     * The schemas the API runs MIGRATIONS for.
     *
     * <p><strong>THIS IS A SUBSET OF {@link #API_SCHEMAS}, AND THE DIFFERENCE IS THE
     * {@code record} ROLE.</strong> The merged-records reader owns no schema and runs no
     * DDL: it is granted SELECT on two tables and nothing more. It does not need an owner
     * pool — an owner pool for it would connect as the superuser and hold DDL rights the
     * reader has no business having.
     *
     * <p>So the pools are built for every role, and the migrations are built only for the
     * schemas that have migrations.
     */
    public static final List<String> MIGRATED_SCHEMAS = List.of(
            "auth",
            "client",
            "session",
            "workflow",
            "shared");

    /**
     * The migration LOCATION that creates the cross-schema merged view.
     *
     * <p><strong>THIS IS NOT A SCHEMA AND NOT A ROLE — IT IS A MIGRATION LOCATION.</strong>
     * The merged view (task 9.8) reads {@code session.kyc_sessions} AND
     * {@code workflow.kyc_applications}, and PostgreSQL resolves a view's references when
     * the view is CREATED. So the view's migration can only run once BOTH schemas have
     * their tables — which means it cannot live in either schema's migration series. A
     * workflow-only test that migrated {@code workflow} alone would fail on it with
     * {@code relation "session.kyc_sessions" does not exist}.
     *
     * <p>So the DDL that creates the view has its own location, and it is applied LAST —
     * after {@code session} and after {@code workflow}. The view still LIVES in the
     * {@code workflow} schema and is still owned by the workflow owner; what changed is
     * only which series creates it, and that is precisely what had to change.
     */
    public static final String RECORD_MIGRATION_LOCATION = "record";

    /**
     * The schema the merged view LIVES in, and therefore the schema the record
     * migration runs against.
     */
    public static final String RECORD_VIEW_SCHEMA = "workflow";

    /**
     * The base JDBC URL. Every datasource differs from this only by nothing at all — the same
     * host, the same port, the same database. Only the credentials differ.
     */
    private String url = "jdbc:postgresql://localhost:5432/ekyc";

    /** The password for every API application role. Overridden per environment. */
    private String password = "ekyc_local_dev";

    /** The maximum pool size for each datasource. */
    private int maximumPoolSize = 5;

    /** The minimum idle connections per datasource. */
    private int minimumIdle = 1;

    /** The connection timeout in milliseconds. */
    private long connectionTimeoutMs = 30000;

    /**
     * The username of the role that OWNS the schemas, used for DDL only.
     *
     * <p>The migrations connect with it, because the application roles deliberately have no
     * DDL rights. No application code ever receives a DataSource built with this username.
     */
    private String ownerUsername = "ek_admin";

    /** The password of the owning role. */
    private String ownerPassword = "ek_admin";

    /**
     * Per-schema username overrides.
     *
     * <p>The default is the convention {@code ekyc_<schema>_app}, which is what
     * {@code init/01-schemas.sql} creates for the thirteen single-role schemas. An entry here
     * overrides that default for one schema. The {@code shared} schema MUST have an entry,
     * because it has two roles (decision D39) and does not follow the convention.
     */
    private Map<String, String> usernames = new LinkedHashMap<>();

    /**
     * Per-schema OWNER username overrides.
     *
     * <p>The owner of four of the API's five schemas is the administrative role
     * {@code ek_admin} — the superuser that {@code init/01-schemas.sql} creates the database
     * with. The {@code shared} schema is the exception: it is owned by
     * {@code ekyc_shared_owner}, a dedicated non-superuser role, because the API must be able
     * to run the outbox migrations against it without holding superuser rights for the whole
     * database (decision D39).
     *
     * <p>Without this override the API's Flyway would try to run the {@code shared} migration
     * as {@code ek_admin} and would create the outbox table owned by the superuser, which
     * breaks the grant model the worker depends on.
     */
    private Map<String, String> ownerUsernames = new LinkedHashMap<>();

    /**
     * Per-schema OWNER password overrides.
     *
     * <p>This exists for the same reason {@link #ownerUsernames} does, and it is NOT optional.
     * The owner roles do not all share one password:
     *
     * <ul>
     *   <li>{@code ek_admin} is the superuser. Its password is {@code ownerPassword}.
     *   <li>{@code ekyc_shared_owner} is an ordinary role created by
     *       {@code init/01-schemas.sql} with the standard application password. It is not the
     *       superuser and does not share the superuser's password.
     * </ul>
     *
     * <p>So the owner pool must be able to pick a password per schema. Without this, the
     * {@code shared} owner pool authenticates as {@code ekyc_shared_owner} with the
     * superuser's password and the connection is rejected with
     * {@code password authentication failed for user "ekyc_shared_owner"} — which is exactly
     * what the first run of this test found.
     */
    private Map<String, String> ownerPasswords = new LinkedHashMap<>();

    public String getUrl() {
        return url;
    }

    public void setUrl(String url) {
        this.url = url;
    }

    public String getPassword() {
        return password;
    }

    public void setPassword(String password) {
        this.password = password;
    }

    public int getMaximumPoolSize() {
        return maximumPoolSize;
    }

    public void setMaximumPoolSize(int maximumPoolSize) {
        this.maximumPoolSize = maximumPoolSize;
    }

    public int getMinimumIdle() {
        return minimumIdle;
    }

    public void setMinimumIdle(int minimumIdle) {
        this.minimumIdle = minimumIdle;
    }

    public long getConnectionTimeoutMs() {
        return connectionTimeoutMs;
    }

    public void setConnectionTimeoutMs(long connectionTimeoutMs) {
        this.connectionTimeoutMs = connectionTimeoutMs;
    }

    public String getOwnerUsername() {
        return ownerUsername;
    }

    public void setOwnerUsername(String ownerUsername) {
        this.ownerUsername = ownerUsername;
    }

    public String getOwnerPassword() {
        return ownerPassword;
    }

    public void setOwnerPassword(String ownerPassword) {
        this.ownerPassword = ownerPassword;
    }

    public Map<String, String> getUsernames() {
        return usernames;
    }

    public void setUsernames(Map<String, String> usernames) {
        this.usernames = usernames == null ? new LinkedHashMap<>() : new LinkedHashMap<>(usernames);
    }

    public Map<String, String> getOwnerUsernames() {
        return ownerUsernames;
    }

    public void setOwnerUsernames(Map<String, String> ownerUsernames) {
        this.ownerUsernames = ownerUsernames == null ? new LinkedHashMap<>() : new LinkedHashMap<>(ownerUsernames);
    }

    public Map<String, String> getOwnerPasswords() {
        return ownerPasswords;
    }

    public void setOwnerPasswords(Map<String, String> ownerPasswords) {
        this.ownerPasswords = ownerPasswords == null ? new LinkedHashMap<>() : new LinkedHashMap<>(ownerPasswords);
    }

    /**
     * Returns the username for a schema — the per-schema override if one is configured,
     * otherwise the {@code ekyc_<schema>_app} convention.
     */
    public String usernameFor(String schema) {
        String override = usernames.get(schema);
        if (override != null && !override.isBlank()) {
            return override;
        }
        return "ekyc_" + schema + "_app";
    }

    /**
     * Returns the OWNER username for a schema — the per-schema override if one is configured,
     * otherwise the administrative {@code ownerUsername}.
     *
     * <p>The override exists for {@code shared} alone, which is owned by
     * {@code ekyc_shared_owner} rather than by the superuser (decision D39).
     */
    public String ownerUsernameFor(String schema) {
        String override = ownerUsernames.get(schema);
        if (override != null && !override.isBlank()) {
            return override;
        }
        return ownerUsername;
    }

    /**
     * Returns the OWNER password for a schema — the per-schema override if one is configured,
     * otherwise the administrative {@code ownerPassword}.
     *
     * <p>The override exists for {@code shared} alone, whose owner
     * ({@code ekyc_shared_owner}) is an ordinary role with the standard application
     * password, not the superuser's.
     */
    public String ownerPasswordFor(String schema) {
        String override = ownerPasswords.get(schema);
        if (override != null && !override.isBlank()) {
            return override;
        }
        return ownerPassword;
    }

    /**
     * Returns the schema a pool's connections pin their search path to.
     *
     * <p><strong>FOR EVERY ROLE EXCEPT {@code record}, THIS IS THE ROLE'S OWN SCHEMA.</strong>
     * The {@code record} role is the exception: it owns no schema, and the merged view it
     * reads — {@code workflow.kyc_record_view} — LIVES in {@code workflow}. So its search
     * path points there.
     *
     * <p>This is a convenience, not the boundary. The boundary is the role's grants: the
     * {@code record} role has no grant on any schema except {@code session} and
     * {@code workflow}, so pinning its search path elsewhere would let it read nothing more.
     *
     * @param schema the pool's name
     * @return the schema to pin the search path to
     */
    public String currentSchemaFor(String schema) {
        if ("record".equals(schema)) {
            return "workflow";
        }
        return schema;
    }

    /**
     * Returns the schemas the API owns, in declaration order.
     */
    public List<String> resolvedSchemas() {
        return new ArrayList<>(API_SCHEMAS);
    }

    /**
     * Returns the schemas the API runs MIGRATIONS for, in declaration order.
     *
     * <p>A strict subset of {@link #resolvedSchemas()} — see {@link #MIGRATED_SCHEMAS}.
     */
    public List<String> resolvedMigratedSchemas() {
        return new ArrayList<>(MIGRATED_SCHEMAS);
    }
}
