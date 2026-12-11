package com.ekyc.api.risk;

import com.ekyc.api.client.ClientAuditService;
import com.ekyc.api.client.ClientTenantScope;
import com.ekyc.api.gateway.GatewayProperties;
import com.ekyc.contracts.envelope.Environment;
import com.fasterxml.jackson.databind.ObjectMapper;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * BUILDS THE RISK MODULE'S COLLABORATORS, OVER A REAL DATABASE.
 *
 * <p><strong>WHY THE RISK MODULE IS BUILT OVER A REAL DATABASE AND NOT A MOCK.</strong> The
 * risk matrix is stored in the {@code client} schema, and its reads and writes are
 * tenant-scoped — the tenant setting is transaction-scoped, and a query made outside a
 * scope matches zero rows SILENTLY. A mock would return the matrix every time and the
 * suite would be green while the live platform reported "no risk matrix" for every
 * tenant. So the fixture builds the real services over the real schema.
 *
 * <p><strong>AND THE TENANT MUST HAVE A MATRIX, OR THE SCORE IS SILENTLY ABSENT.</strong>
 * The migration gives every tenant the platform's default matrix at version 1 — so a
 * tenant created by the fixture has one, and the submission path scores the case.
 */
public final class RiskTestFixture {

    private RiskTestFixture() {
    }

    /**
     * The risk module, built over the client pool.
     *
     * @param clientDataSource the client pool
     * @return the scoring service, the matrix service and the client scope
     */
    public static Wiring build(DataSource clientDataSource) {

        GatewayProperties gatewayProperties = new GatewayProperties();
        gatewayProperties.setEnvironment(Environment.SANDBOX);

        JdbcTemplate clientTemplate = new JdbcTemplate(clientDataSource);

        ClientTenantScope clientScope = new ClientTenantScope(clientTemplate, gatewayProperties);

        ClientAuditService auditService =
                new ClientAuditService(clientTemplate, clientScope);

        RiskMatrixService matrixService =
                new RiskMatrixService(clientTemplate, clientScope, auditService);

        ObjectMapper objectMapper = new ObjectMapper();

        RiskScoringService scoringService =
                new RiskScoringService(clientTemplate, clientScope, matrixService, objectMapper);

        return new Wiring(scoringService, matrixService, clientScope);
    }

    /**
     * What the fixture built.
     *
     * @param scoringService the scoring service
     * @param matrixService  the matrix service
     * @param clientScope    the client module's tenant scope
     */
    public record Wiring(
            RiskScoringService scoringService,
            RiskMatrixService matrixService,
            ClientTenantScope clientScope) {
    }
}
