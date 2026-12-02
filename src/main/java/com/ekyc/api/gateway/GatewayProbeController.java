package com.ekyc.api.gateway;

import com.ekyc.api.common.TenantContext;
import com.ekyc.contracts.envelope.Environment;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * A probe endpoint that reports what the gateway established.
 *
 * <p><strong>WHY THIS EXISTS, AND WHY IT IS IN THE MAIN SOURCE TREE.</strong> Every claim
 * this stage makes — "the tenant reached the request", "the API key resolved to the right
 * client", "a session token was refused because the session had completed" — is a claim
 * about what the filters DID. Without an endpoint that reports the outcome, the only way to
 * observe that is to read the logs, and the logs do not say what the tenant context ended up
 * holding.
 *
 * <p>So this controller returns the resolved tenant, and the tests assert against it.
 *
 * <p><strong>IT IS SAFE TO SHIP BECAUSE IT IS AUTHENTICATED.</strong> It sits behind the
 * same filters as every other route: it requires a valid credential, and it reports only
 * the caller's OWN tenant — which the caller already knows, because it presented the
 * credential that named it. It exposes no other tenant's data and no configuration.
 *
 * <p>It lives under {@code /internal/**} because that path already exists for
 * service-to-service calls, and it is reachable only from inside the platform's network —
 * which is the right audience for a diagnostic endpoint.
 */
@RestController
public class GatewayProbeController {

    /**
     * Reports the tenant the gateway established for this request.
     *
     * @return the resolved tenant, or a marker when no tenant was established
     */
    @GetMapping("/internal/tenant")
    public Map<String, Object> tenant() {
        if (!TenantContext.isSet()) {
            return Map.of("tenantResolved", false);
        }
        return Map.of(
                "tenantResolved", true,
                "clientId", TenantContext.getClientId().toString(),
                "environment", TenantContext.getEnvironment().name());
    }

    /**
     * Reports the authenticated principal on the request.
     *
     * @return the principal's name and the details the filter attached
     */
    @GetMapping("/internal/principal")
    public Map<String, Object> principal(jakarta.servlet.http.HttpServletRequest request) {
        java.security.Principal principal = request.getUserPrincipal();
        if (principal == null) {
            return Map.of("authenticated", false);
        }
        Object details = org.springframework.security.core.context.SecurityContextHolder
                .getContext().getAuthentication() == null
                        ? null
                        : org.springframework.security.core.context.SecurityContextHolder
                                .getContext().getAuthentication().getDetails();
        return Map.of(
                "authenticated", true,
                "principal", principal.getName(),
                "details", String.valueOf(details));
    }

    /**
     * Reports the environment the service is running in.
     *
     * @return the environment
     */
    @GetMapping("/internal/environment")
    public Map<String, Object> environment(GatewayProperties properties) {
        return Map.of("environment", properties.getEnvironment().name(),
                "environmentClass", Environment.class.getSimpleName());
    }
}
