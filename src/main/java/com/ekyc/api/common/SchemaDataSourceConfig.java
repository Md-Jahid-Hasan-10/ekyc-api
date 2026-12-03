package com.ekyc.api.common;

import com.zaxxer.hikari.HikariDataSource;
import java.util.LinkedHashMap;
import java.util.Map;
import javax.sql.DataSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Builds one {@link DataSource} per schema, each bound to that schema's own Postgres role.
 *
 * <p><strong>The mechanism that enforces the module boundary.</strong> Postgres roles, not
 * application discipline. The API connects to the same database as the worker, but as five
 * different roles. The {@code ekyc_client_app} role has {@code USAGE} on the {@code client}
 * schema and nothing else, so a client query against {@code auth} is rejected by the database
 * with {@code permission denied for schema}.
 *
 * <p><strong>Why a DataSource per schema and not one per role.</strong> A DataSource is a
 * connection pool, and every connection in it authenticates with one username. Five schemas
 * with five roles therefore need five pools. Each pool is small (5 connections by default) —
 * the API is not a high-throughput request server, and five pools of five is a smaller
 * footprint than one pool of twenty-five.
 *
 * <p><strong>Which pool is "the" one.</strong> The {@code shared} DataSource is marked
 * {@link Primary}: the outbox and the dedup table live in {@code shared}, and several pieces
 * of shared infrastructure want a default {@link JdbcTemplate} without having to name a
 * schema. Every component that touches a capability schema must still ask for that schema's
 * DataSource explicitly.
 */
@Configuration
@EnableConfigurationProperties(SchemaDataSourceProperties.class)
public class SchemaDataSourceConfig {

    /**
     * The bean name prefix for the per-schema DataSources.
     *
     * <p>A component asks for one by name: {@code @Qualifier("clientDataSource")}. The
     * qualifier IS the schema, so the code says which schema it means and the bean names
     * cannot drift from the schema names.
     */
    public static final String DATASOURCE_PREFIX = "schemaDataSource";

    /**
     * Creates one Hikari pool per schema, bound to that schema's application role.
     *
     * <p>Each pool is created eagerly at startup rather than lazily, so a misconfigured
     * datasource fails the context at boot instead of at the first request — which is the
     * failure mode MASTER.md warns about: "the API looks healthy, the worker looks healthy,
     * the product silently loses events".
     */
    @Bean
    public Map<String, DataSource> schemaDataSources(SchemaDataSourceProperties properties) {
        Map<String, DataSource> sources = new LinkedHashMap<>();
        for (String schema : properties.resolvedSchemas()) {
            sources.put(schema, createDataSource(properties, schema));
        }
        return sources;
    }

    /**
     * Creates one Hikari pool per schema, bound to that schema's OWNER role.
     *
     * <p>The owner role owns the schema and may run DDL. The application role may not. The
     * API needs both: the migrations run as the owner (they create tables and RLS policies),
     * while the application connects as the restricted role.
     *
     * <p>The owner role is the superuser that {@code init/01-schemas.sql} creates the
     * database with. It is used for DDL only; no application code ever receives one of these
     * DataSources.
     *
     * <p><strong>AND THE {@code record} ROLE GETS NO OWNER POOL.</strong> It owns no schema
     * and runs no DDL — it is granted SELECT on two tables and nothing more. Building an
     * owner pool for it would connect as the superuser and hand a read-only role DDL rights
     * it has no business having.
     */
    @Bean
    public Map<String, DataSource> schemaOwnerDataSources(SchemaDataSourceProperties properties) {
        Map<String, DataSource> sources = new LinkedHashMap<>();
        for (String schema : properties.resolvedMigratedSchemas()) {
            sources.put(schema, createOwnerDataSource(properties, schema));
        }
        return sources;
    }

    private HikariDataSource createDataSource(SchemaDataSourceProperties properties, String schema) {
        HikariDataSource dataSource = new HikariDataSource();
        dataSource.setPoolName("ekyc-api-" + schema + "-pool");
        dataSource.setJdbcUrl(properties.getUrl());
        dataSource.setUsername(properties.usernameFor(schema));
        dataSource.setPassword(properties.getPassword());
        dataSource.setMaximumPoolSize(properties.getMaximumPoolSize());
        dataSource.setMinimumIdle(properties.getMinimumIdle());
        dataSource.setConnectionTimeout(properties.getConnectionTimeoutMs());
        // The currentSchema pins the search path for every connection in the pool. It is a
        // convenience, not the boundary — the boundary is the role's grants. The search path
        // only decides which schema an unqualified table name resolves to.
        dataSource.setSchema(properties.currentSchemaFor(schema));
        return dataSource;
    }

    private HikariDataSource createOwnerDataSource(SchemaDataSourceProperties properties, String schema) {
        HikariDataSource dataSource = new HikariDataSource();
        dataSource.setPoolName("ekyc-api-" + schema + "-owner-pool");
        dataSource.setJdbcUrl(properties.getUrl());
        dataSource.setUsername(properties.ownerUsernameFor(schema));
        dataSource.setPassword(properties.ownerPasswordFor(schema));
        dataSource.setMaximumPoolSize(2);
        dataSource.setMinimumIdle(0);
        dataSource.setConnectionTimeout(properties.getConnectionTimeoutMs());
        dataSource.setSchema(schema);
        return dataSource;
    }

    /**
     * The default {@link JdbcTemplate}, bound to the {@code shared} schema.
     *
     * <p>{@code shared} holds the outbox and the dedup table — the two structures every
     * module touches. Making it the default means shared infrastructure does not have to name
     * a schema at every call site, while the capability modules still do.
     */
    @Bean
    @Primary
    public JdbcTemplate sharedJdbcTemplate(Map<String, DataSource> schemaDataSources) {
        return new JdbcTemplate(schemaDataSources.get("shared"));
    }

    /**
     * A {@link JdbcTemplate} per schema, named after the schema.
     *
     * <p>A component takes the one it needs with a qualifier:
     * {@code @Qualifier("clientJdbcTemplate") JdbcTemplate jdbc}. The name and the schema are
     * the same word, so a reviewer can see at the injection point which schema a query will
     * reach.
     */
    @Bean
    public Map<String, JdbcTemplate> schemaJdbcTemplates(Map<String, DataSource> schemaDataSources) {
        Map<String, JdbcTemplate> templates = new LinkedHashMap<>();
        schemaDataSources.forEach((schema, dataSource) -> templates.put(schema, new JdbcTemplate(dataSource)));
        return templates;
    }

    /**
     * A {@link JdbcTemplate} per schema, as INDIVIDUALLY NAMED BEANS.
     *
     * <p><strong>WHY BOTH THIS AND THE MAP.</strong> The map is convenient for code that
     * iterates over every schema — the Flyway factory does. But a map cannot be injected with
     * a qualifier: {@code @Qualifier("clientJdbcTemplate")} names a BEAN, and the map's
     * entries are not beans. Without these named beans, the only way to reach the client
     * schema is to inject the whole map and pull the entry out by key — which loses the
     * type safety and the reviewability that a qualifier gives at the injection point.
     *
     * <p><strong>THE QUALIFIER NAME IS THE SCHEMA NAME.</strong> There is no mapping to
     * remember: {@code clientJdbcTemplate} is the client schema's template, full stop. A
     * component that asks for {@code @Qualifier("authJdbcTemplate")} physically cannot
     * reach the client schema.
     */
    @Bean
    public JdbcTemplate authJdbcTemplate(Map<String, DataSource> schemaDataSources) {
        return new JdbcTemplate(schemaDataSources.get("auth"));
    }

    /**
     * The {@code client} schema's template. See {@link #authJdbcTemplate(Map)}.
     */
    @Bean
    public JdbcTemplate clientJdbcTemplate(Map<String, DataSource> schemaDataSources) {
        return new JdbcTemplate(schemaDataSources.get("client"));
    }

    /**
     * The {@code session} schema's template. See {@link #authJdbcTemplate(Map)}.
     */
    @Bean
    public JdbcTemplate sessionJdbcTemplate(Map<String, DataSource> schemaDataSources) {
        return new JdbcTemplate(schemaDataSources.get("session"));
    }

    /**
     * The {@code workflow} schema's template. See {@link #authJdbcTemplate(Map)}.
     */
    @Bean
    public JdbcTemplate workflowJdbcTemplate(Map<String, DataSource> schemaDataSources) {
        return new JdbcTemplate(schemaDataSources.get("workflow"));
    }

    /**
     * The merged-records reader's template — the {@code ekyc_record_view} role.
     *
     * <p><strong>THIS IS THE SIXTH POOL, AND IT IS THE ONLY ONE THAT CROSSES A SCHEMA
     * BOUNDARY.</strong> Every other template's role holds USAGE on exactly one schema. This
     * one holds USAGE on {@code session} and {@code workflow} and SELECT on two tables, and
     * it is the only role that may read {@code workflow.kyc_record_view}.
     *
     * <p>It exists because the merged view cannot be read by the {@code workflow} role —
     * that role has no grant on the {@code session} schema, which is the boundary working.
     * The view is the sanctioned way across it, and this pool is the only way to the view.
     */
    @Bean
    public JdbcTemplate recordJdbcTemplate(Map<String, DataSource> schemaDataSources) {
        return new JdbcTemplate(schemaDataSources.get("record"));
    }
}
