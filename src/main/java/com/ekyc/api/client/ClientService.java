package com.ekyc.api.client;

import com.ekyc.api.client.model.Client;
import com.ekyc.api.client.model.ClientSettings;
import com.ekyc.api.client.model.NotificationPreferences;
import com.ekyc.contracts.envelope.Environment;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * The tenant itself — its row, its settings, its notification preferences.
 *
 * <p><strong>THE TENANT ROW IS READ THROUGH THE ORDINARY POLICY, AND SO IS EVERYTHING
 * ELSE HERE.</strong> Every query in this class carries {@code client_id = ?} or
 * {@code id = ?} and runs inside {@link ClientTenantScope}, so the RLS policy is a second
 * line of defence rather than the only one. The pre-tenant lookup pattern — the SECURITY
 * DEFINER function that finds the tenant from a credential — is used only where the tenant
 * is being DISCOVERED, never here.
 *
 * <p><strong>THE SETTINGS ROW AND THE PREFERENCES ROW ARE BOTH OPTIONAL, AND THE MISSING
 * CASE IS A REAL ANSWER.</strong> A tenant that has been onboarded but never configured
 * has no settings row. That is not an error — it is a tenant whose defaults apply — and
 * this service reports the absence so the caller can show the defaults rather than an empty
 * screen.
 */
@Service
public class ClientService {

    private static final Logger log = LoggerFactory.getLogger(ClientService.class);

    private final JdbcTemplate clientJdbcTemplate;

    private final ClientTenantScope tenantScope;

    public ClientService(
            @org.springframework.beans.factory.annotation.Qualifier("clientJdbcTemplate")
            JdbcTemplate clientJdbcTemplate,
            ClientTenantScope tenantScope) {
        this.clientJdbcTemplate = clientJdbcTemplate;
        this.tenantScope = tenantScope;
    }

    /**
     * Reads the tenant's row.
     *
     * @param clientId the tenant
     * @return the tenant
     */
    public Client read(UUID clientId) {
        return tenantScope.inScope(clientId, () -> {
            List<Client> rows = clientJdbcTemplate.query("""
                    SELECT id, name, environment, status, contact_email, created_at, updated_at,
                           is_platform
                    FROM client.clients
                    WHERE id = ?
                    """, (resultSet, rowNum) -> new Client(
                            resultSet.getObject("id", UUID.class),
                            resultSet.getString("name"),
                            Environment.valueOf(resultSet.getString("environment")),
                            resultSet.getString("status"),
                            resultSet.getString("contact_email"),
                            resultSet.getTimestamp("created_at").toInstant(),
                            resultSet.getTimestamp("updated_at").toInstant(),
                            resultSet.getBoolean("is_platform")),
                    clientId);

            if (rows.isEmpty()) {
                // The same message the module uses for every missing resource. A tenant
                // that exists but is not this caller's would produce a different answer,
                // and that difference is an existence oracle across tenants.
                throw new ClientExceptions.NotFound("No client with that id exists.");
            }

            return rows.get(0);
        });
    }

    /**
     * Reads the tenant's settings, or null when it has none.
     *
     * @param clientId the tenant
     * @return the settings, or null
     */
    public ClientSettings readSettings(UUID clientId) {
        return tenantScope.inScope(clientId, () -> {
            List<ClientSettings> rows = clientJdbcTemplate.query("""
                    SELECT client_id, allowed_frame_origins::text, session_expiry_days,
                           re_kyc_interval_days, branch_selection_mode,
                           enforce_phone_uniqueness, notification_preferences_id,
                           created_at, updated_at
                    FROM client.client_settings
                    WHERE client_id = ?
                    """, (resultSet, rowNum) -> new ClientSettings(
                            resultSet.getObject("client_id", UUID.class),
                            parseStringList(resultSet.getString("allowed_frame_origins")),
                            resultSet.getInt("session_expiry_days"),
                            resultSet.getInt("re_kyc_interval_days"),
                            resultSet.getString("branch_selection_mode"),
                            resultSet.getBoolean("enforce_phone_uniqueness"),
                            resultSet.getObject("notification_preferences_id", UUID.class),
                            resultSet.getTimestamp("created_at").toInstant(),
                            resultSet.getTimestamp("updated_at").toInstant()),
                    clientId);

            return rows.isEmpty() ? null : rows.get(0);
        });
    }

    /**
     * Reads the tenant's notification preferences, or null when it has none.
     *
     * @param clientId the tenant
     * @return the preferences, or null
     */
    public NotificationPreferences readNotificationPreferences(UUID clientId) {
        return tenantScope.inScope(clientId, () -> {
            List<NotificationPreferences> rows = clientJdbcTemplate.query("""
                    SELECT id, client_id, email_enabled, sms_enabled, branch_alerts_enabled,
                           decision_email_enabled, decision_sms_enabled, templates::text, updated_at
                    FROM client.notification_preferences
                    WHERE client_id = ?
                    """, (resultSet, rowNum) -> new NotificationPreferences(
                            resultSet.getObject("id", UUID.class),
                            resultSet.getObject("client_id", UUID.class),
                            resultSet.getBoolean("email_enabled"),
                            resultSet.getBoolean("sms_enabled"),
                            resultSet.getBoolean("branch_alerts_enabled"),
                            resultSet.getBoolean("decision_email_enabled"),
                            resultSet.getBoolean("decision_sms_enabled"),
                            resultSet.getString("templates"),
                            resultSet.getTimestamp("updated_at").toInstant()),
                    clientId);

            return rows.isEmpty() ? null : rows.get(0);
        });
    }

    /**
     * Creates the tenant's settings row, if it has none.
     *
     * <p><strong>THIS IS AN UPSERT, AND THAT IS DELIBERATE.</strong> The settings row's
     * primary key IS the tenant's id, so a second write would collide. The tenant's
     * onboarding creates the row; this method exists for the case where the row was never
     * created, and it must not fail on the tenant that already has one.
     *
     * @param clientId the tenant
     * @return the settings
     */
    public ClientSettings createSettingsIfAbsent(UUID clientId) {
        return tenantScope.inScope(clientId, () -> {
            Instant now = Instant.now();

            clientJdbcTemplate.update("""
                    INSERT INTO client.client_settings (client_id, created_at, updated_at)
                    VALUES (?, ?, ?)
                    ON CONFLICT (client_id) DO NOTHING
                    """,
                    clientId,
                    java.sql.Timestamp.from(now),
                    java.sql.Timestamp.from(now));

            log.info("Settings for tenant {} were created if absent", clientId);

            return readSettings(clientId);
        });
    }

    /**
     * Parses a jsonb string array.
     *
     * @param json the JSON text, or null
     * @return the values
     */
    private List<String> parseStringList(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper()
                    .readValue(json,
                            new com.fasterxml.jackson.core.type.TypeReference<List<String>>() {
                            });
        } catch (com.fasterxml.jackson.core.JsonProcessingException exception) {
            throw new IllegalStateException(
                    "The stored origin list could not be parsed. It was written by this "
                            + "platform, so this is a defect, not bad data.", exception);
        }
    }
}
