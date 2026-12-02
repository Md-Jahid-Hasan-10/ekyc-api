package com.ekyc.api.client;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;

/**
 * Proves WHERE each client endpoint lives, and why.
 *
 * <p><strong>THE BOOTSTRAP DEADLOCK, AND WHY IT NEEDS A TEST.</strong>
 *
 * <p>The API key management endpoints were originally on {@code /api/v1/client/**}, on the
 * reasoning that "a machine manages machine credentials". That produced an unbreakable
 * deadlock: the API-key filter guards {@code /api/v1/**}, so
 * {@code POST /api/v1/client/api-keys} demanded an API key — and refused every bank that
 * had no key yet, which is every bank on its first day. The only way to obtain the
 * credential needed to create the credential was to already have it.
 *
 * <p>Found by running the live API. The response was a clean 401 — the same 401 a caller
 * with a wrong key would have got — so nothing said "you have no keys yet, and you cannot
 * make one".
 *
 * <p><strong>WHY A ROUTE-PLACEMENT TEST AND NOT AN INTEGRATION TEST.</strong> An
 * integration test would prove that a staff JWT can create a key. It would NOT prove that
 * the key-management endpoints are ABSENT from the API route — because an integration test
 * that calls the API-route path and expects a 401 would also pass if the path were
 * missing entirely, or if it 404'd for an unrelated reason. A test that reads the
 * controller's MAPPING ANNOTATIONS can make the stronger claim: "no endpoint that manages
 * API keys is mapped under {@code /api/v1/}", which is the property that actually prevents
 * the deadlock from coming back.
 *
 * <p><strong>WHY THIS IS A PURE REFLECTION TEST.</strong> No container, no database. The
 * thing being guarded is a fact about a set of strings, and the right size for a fact
 * about a set of strings is a test that reads the strings.
 */
class ClientRoutePlacementTest {

    /**
     * Every path the client controller maps, with the HTTP method it maps it for.
     */
    private static List<String> mappedPaths() {
        List<String> paths = new ArrayList<>();

        RequestMapping classMapping = AnnotatedElementUtils.findMergedAnnotation(
                ClientController.class, RequestMapping.class);
        // The controller maps ABSOLUTE paths, so the class-level value is usually empty.
        String prefix = "";
        if (classMapping != null && classMapping.value().length > 0) {
            prefix = classMapping.value()[0];
        }

        for (Method method : ClientController.class.getDeclaredMethods()) {
            for (String verb : List.of("GET", "POST", "PUT", "DELETE", "PATCH")) {
                for (String path : pathsOf(method, verb)) {
                    paths.add(verb + " " + prefix + path);
                }
            }
        }

        return paths;
    }

    /**
     * The paths one method maps, for one HTTP verb.
     *
     * <p>The verb-specific annotations ({@code @GetMapping} and friends) are each
     * meta-annotated with {@code @RequestMapping}, so they are read through Spring's
     * {@link AnnotatedElementUtils} — which understands composed annotations — rather
     * than by looking for an annotation whose simple name ends in "Mapping".
     *
     * @param method the method
     * @param verb   the HTTP verb
     * @return the paths
     */
    private static List<String> pathsOf(Method method, String verb) {
        RequestMapping mapping = AnnotatedElementUtils.findMergedAnnotation(method,
                RequestMapping.class);

        if (mapping == null) {
            return List.of();
        }

        RequestMethod[] methods = mapping.method();

        if (methods.length == 0) {
            return List.of();
        }

        boolean matches = java.util.Arrays.stream(methods)
                .anyMatch(candidate -> candidate.name().equals(verb));

        if (!matches) {
            return List.of();
        }

        return List.of(mapping.value());
    }

    @Test
    @DisplayName("NO endpoint that manages API keys is mapped under /api/v1/ — the "
            + "bootstrap deadlock cannot come back")
    void noApiKeyManagementEndpointIsOnTheApiRoute() {
        List<String> apiKeyPaths = mappedPaths().stream()
                .filter(path -> path.contains("/api-keys"))
                .toList();

        assertThat(apiKeyPaths)
                .as("creating an API key must not require an API key")
                .isNotEmpty();

        assertThat(apiKeyPaths)
                .as("every API-key endpoint must be on the DASHBOARD route, where the "
                        + "staff JWT authenticates a tenant admin")
                .allSatisfy(path -> assertThat(path)
                        .as("API key management on the API route is the bootstrap deadlock")
                        .contains("/dashboard/v1/client/api-keys"));
    }

    @Test
    @DisplayName("the API-key management endpoints ARE on the dashboard route — a bank can "
            + "reach its first key")
    void theApiKeyEndpointsAreOnTheDashboardRoute() {
        List<String> paths = mappedPaths();

        assertThat(paths).contains(
                "POST /dashboard/v1/client/api-keys",
                "GET /dashboard/v1/client/api-keys",
                "POST /dashboard/v1/client/api-keys/{keyId}/rotate",
                "DELETE /dashboard/v1/client/api-keys/{keyId}");
    }

    @Test
    @DisplayName("the CONFIG VERSION endpoints stay on the API route — a bank configures "
            + "its flow with the key it already has")
    void theConfigVersionEndpointsStayOnTheApiRoute() {
        List<String> paths = mappedPaths();

        assertThat(paths).contains(
                "GET /api/v1/client/config-versions",
                "POST /api/v1/client/config-versions",
                "PUT /api/v1/client/config-versions/{versionId}",
                "POST /api/v1/client/config-versions/{versionId}/publish");
    }

    @Test
    @DisplayName("the COMPLIANCE POLICY endpoints are on the dashboard route — the task "
            + "asks for a TENANT_ADMIN, and the actor in the trail is a person")
    void theCompliancePolicyEndpointsAreOnTheDashboardRoute() {
        List<String> paths = mappedPaths();

        assertThat(paths).contains(
                "GET /dashboard/v1/client/compliance-policies",
                "PATCH /dashboard/v1/client/compliance-policies");
    }

    @Test
    @DisplayName("EVERY endpoint on the API route is a config-version endpoint — the API "
            + "route never manages credentials")
    void everyApiRouteEndpointIsAConfigVersionEndpoint() {
        List<String> apiRoutePaths = mappedPaths().stream()
                .filter(path -> path.contains("/api/v1/"))
                .toList();

        assertThat(apiRoutePaths)
                .as("the API route must not carry credential management — that is what "
                        + "put the bootstrap behind the API-key filter")
                .isNotEmpty()
                .allSatisfy(path -> assertThat(path).contains("/config-versions"));
    }
}
