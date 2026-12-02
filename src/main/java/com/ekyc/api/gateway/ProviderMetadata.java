package com.ekyc.api.gateway;

/**
 * What a provider tells the platform about itself.
 *
 * <p>Every external capability — OCR, liveness, face match, screening, email, SMS — sits
 * behind an interface with more than one implementation. A mock and a real vendor are the
 * same interface. Nothing in the type system distinguishes them, and nothing in a type
 * system SHOULD: the mock is the correct implementation in a sandbox, and calling it a
 * different type would push a configuration decision into a compile-time one.
 *
 * <p>So the distinction is a piece of DATA, and this is the shape it takes.
 *
 * <p><strong>WHY THIS EXISTS AT ALL.</strong> The single most damaging mistake this product
 * can make is a pilot bank trusting a mock liveness or screening result. That failure has
 * no symptom: every check passes, every audit row is written, the session completes — and
 * the result is fiction. It would be discovered at the worst possible moment, by a real
 * customer being wrongly cleared.
 *
 * <p>A guard that refuses to start is the only defence that does not depend on somebody
 * remembering to check.
 *
 * <p><strong>WHY IT IS AN INTERFACE AND NOT AN ANNOTATION.</strong> An annotation
 * ({@code @ProductionReady}) would be checked at compile time or by a scanner, and both of
 * those run OUTSIDE the Spring context — so the check would be a build-time fact, and a
 * build-time fact about a RUNTIME configuration is the wrong shape. The provider that
 * matters is the one that got selected by the profile, and only the context knows that.
 */
public interface ProviderMetadata {

    /**
     * The provider's name, as it appears in the configuration and in the audit trail.
     *
     * <p>This is the string that ends up in the {@code provider.name} field of a
     * verification finding, and it is what an investigator reads when asking "what
     * actually decided this?". It must be stable enough to be read months later.
     */
    String name();

    /**
     * The provider's model version.
     *
     * <p>A vendor that silently upgrades its model changes the meaning of every result it
     * produced before the upgrade. Recording the version is what makes that visible later.
     */
    String modelVersion();

    /**
     * Whether this provider may be trusted with a real customer's verification.
     *
     * <p>{@code false} for every mock and every open-source implementation. The prod
     * profile refuses to start if any provider answers {@code false} — see
     * {@link ProdProfileProviderGuard}.
     */
    boolean productionReady();
}
