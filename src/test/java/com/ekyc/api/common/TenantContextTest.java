package com.ekyc.api.common;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ekyc.contracts.envelope.Environment;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link TenantContext}.
 *
 * <p>This is a plain unit test — no Spring, no database, no Docker. It runs in the surefire
 * phase, so it is part of every {@code ./mvnw clean verify}.
 *
 * <p><strong>What it must prove.</strong> The context is set, read, and cleared correctly —
 * including on exception. The last part is the whole point: a ThreadLocal that survives a
 * thrown exception is a ThreadLocal that leaks the tenant into the next request on the same
 * pooled thread.
 */
class TenantContextTest {

    private static final UUID TENANT_A = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID TENANT_B = UUID.fromString("22222222-2222-2222-2222-222222222222");

    @AfterEach
    void clearContext() {
        TenantContext.clear();
    }

    @Test
    @DisplayName("the context is unset to begin with")
    void contextStartsUnset() {
        assertThat(TenantContext.isSet())
                .as("a fresh thread must have no tenant context")
                .isFalse();
        assertThat(TenantContext.get())
                .as("get() must return null when nothing is set")
                .isNull();
    }

    @Test
    @DisplayName("getClientId throws when the context is unset")
    void getClientIdThrowsWhenUnset() {
        assertThatThrownBy(TenantContext::getClientId)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("No TenantContext is set");
    }

    @Test
    @DisplayName("getEnvironment throws when the context is unset")
    void getEnvironmentThrowsWhenUnset() {
        assertThatThrownBy(TenantContext::getEnvironment)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("No TenantContext is set");
    }

    @Test
    @DisplayName("set, then read, then clear")
    void setReadClear() {
        TenantContext.set(TENANT_A, Environment.SANDBOX);

        assertThat(TenantContext.isSet()).isTrue();
        assertThat(TenantContext.getClientId()).isEqualTo(TENANT_A);
        assertThat(TenantContext.getEnvironment()).isEqualTo(Environment.SANDBOX);

        TenantContext.clear();

        assertThat(TenantContext.isSet()).isFalse();
        assertThatThrownBy(TenantContext::getClientId)
                .as("getClientId() must throw after clear() — this is the leak the task warns "
                        + "about: a pooled thread that keeps the context gives the next request "
                        + "the previous tenant's identity")
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("clear is idempotent")
    void clearIsIdempotent() {
        // A finally block calls clear() unconditionally. It must not throw when there was
        // nothing to clear.
        TenantContext.clear();
        TenantContext.clear();

        assertThat(TenantContext.isSet()).isFalse();
    }

    @Test
    @DisplayName("the context can be replaced")
    void contextCanBeReplaced() {
        TenantContext.set(TENANT_A, Environment.SANDBOX);
        TenantContext.set(TENANT_B, Environment.PRODUCTION);

        assertThat(TenantContext.getClientId()).isEqualTo(TENANT_B);
        assertThat(TenantContext.getEnvironment()).isEqualTo(Environment.PRODUCTION);
    }

    @Test
    @DisplayName("set rejects a null client id")
    void setRejectsNullClientId() {
        assertThatThrownBy(() -> TenantContext.set(null, Environment.SANDBOX))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("clientId must not be null");
    }

    @Test
    @DisplayName("set rejects a null environment")
    void setRejectsNullEnvironment() {
        assertThatThrownBy(() -> TenantContext.set(TENANT_A, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("environment must not be null");
    }

    @Test
    @DisplayName("a failed request still clears the context")
    void failedRequestStillClearsTheContext() {
        // The scenario the class javadoc warns about: an exception mid-request, the finally
        // block runs, and the thread goes back to the pool clean.
        try {
            TenantContext.set(TENANT_A, Environment.SANDBOX);
            throw new RuntimeException("the request failed");
        } catch (RuntimeException expected) {
            // The point of the test is what happens AFTER this.
        } finally {
            TenantContext.clear();
        }

        assertThat(TenantContext.isSet())
                .as("the context must not survive a failed request")
                .isFalse();
    }

    @Test
    @DisplayName("the context does not leak to another thread")
    void contextDoesNotLeakAcrossThreads() throws Exception {
        TenantContext.set(TENANT_A, Environment.SANDBOX);

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<Boolean> leaked = executor.submit(() -> TenantContext.isSet());
            assertThat(leaked.get())
                    .as("a ThreadLocal must not be visible to a different thread — if it were, "
                            + "the context would not be per-request at all")
                    .isFalse();
        } finally {
            executor.shutdownNow();
        }

        assertThat(TenantContext.getClientId())
                .as("the setting thread must still have its own context")
                .isEqualTo(TENANT_A);
    }

    @Test
    @DisplayName("two threads can hold different tenants at the same time")
    void twoThreadsHoldDifferentTenants() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<UUID> a = executor.submit(() -> {
                TenantContext.set(TENANT_A, Environment.SANDBOX);
                try {
                    return TenantContext.getClientId();
                } finally {
                    TenantContext.clear();
                }
            });
            Future<UUID> b = executor.submit(() -> {
                TenantContext.set(TENANT_B, Environment.PRODUCTION);
                try {
                    return TenantContext.getClientId();
                } finally {
                    TenantContext.clear();
                }
            });

            assertThat(a.get()).isEqualTo(TENANT_A);
            assertThat(b.get()).isEqualTo(TENANT_B);
        } finally {
            executor.shutdownNow();
        }
    }
}
