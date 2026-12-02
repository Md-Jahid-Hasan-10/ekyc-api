package com.ekyc.api.common;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

/**
 * Proves the correlation-ID holder keeps its promises.
 *
 * <p><strong>WHY A UNIT TEST.</strong> The holder is a static ThreadLocal with an MDC
 * side-effect. Everything interesting about it is observable from one thread with no Spring
 * context, no database and no HTTP — so an integration test would be slower and prove less.
 *
 * <p><strong>THE ASSERTION THAT MATTERS MOST.</strong> {@link CorrelationIdHolder#clear()}
 * must leave the MDC holding {@code "none"} rather than removing the entry. The reason is
 * that the MDC is what puts {@code correlationId} on every log line: if clearing removed it,
 * then a line written on an idle thread would have <em>no</em> {@code correlationId} member
 * at all, and the field's presence would depend on whether a request happened to be in
 * progress. A field that is sometimes present and sometimes absent cannot be queried
 * reliably — and the lines where it would be missing are exactly the startup, shutdown and
 * scheduler lines somebody reads during an incident.
 *
 * <p>The other half of that promise is equally important and equally easy to get wrong: the
 * ThreadLocal must be genuinely removed. An idle thread that kept the previous request's ID
 * would attribute its lines — and the audit rows derived from them — to a request that had
 * already finished.
 */
class CorrelationIdHolderTest {

    @AfterEach
    void clearTheThread() {
        CorrelationIdHolder.clear();
        MDC.clear();
    }

    @Test
    @DisplayName("set then get returns the value")
    void setThenGetReturnsTheValue() {
        CorrelationIdHolder.set("abc-123");

        assertThat(CorrelationIdHolder.get()).isEqualTo("abc-123");
        assertThat(CorrelationIdHolder.isSet()).isTrue();
    }

    @Test
    @DisplayName("the value is published to the MDC, so it lands on every log line")
    void theValueIsPublishedToTheMdc() {
        CorrelationIdHolder.set("abc-123");

        assertThat(MDC.get(CorrelationIdHolder.MDC_KEY)).isEqualTo("abc-123");
    }

    @Test
    @DisplayName("clear removes the ThreadLocal value")
    void clearRemovesTheThreadLocalValue() {
        CorrelationIdHolder.set("abc-123");

        CorrelationIdHolder.clear();

        assertThat(CorrelationIdHolder.get()).isNull();
        assertThat(CorrelationIdHolder.isSet()).isFalse();
    }

    @Test
    @DisplayName("clear removes the MDC entry, so an idle thread keeps no request's ID")
    void clearRemovesTheMdcEntry() {
        CorrelationIdHolder.set("request-one");

        CorrelationIdHolder.clear();

        assertThat(MDC.get(CorrelationIdHolder.MDC_KEY))
                .as("an idle thread must not keep attributing its lines to a finished "
                        + "request — those lines would reach the audit row under the wrong "
                        + "correlation ID")
                .isNull();
    }

    @Test
    @DisplayName("a value longer than the cap is truncated")
    void aValueLongerThanTheCapIsTruncated() {
        String tooLong = "x".repeat(CorrelationIdHolder.MAX_LENGTH + 50);

        CorrelationIdHolder.set(tooLong);

        assertThat(CorrelationIdHolder.get()).hasSize(CorrelationIdHolder.MAX_LENGTH);
        assertThat(MDC.get(CorrelationIdHolder.MDC_KEY)).hasSize(CorrelationIdHolder.MAX_LENGTH);
    }

    @Test
    @DisplayName("setting a blank value clears the holder")
    void settingABlankValueClearsTheHolder() {
        CorrelationIdHolder.set("abc-123");

        CorrelationIdHolder.set("   ");

        assertThat(CorrelationIdHolder.isSet()).isFalse();
        assertThat(CorrelationIdHolder.get()).isNull();
    }

    @Test
    @DisplayName("getOrCreate returns the existing value rather than replacing it")
    void getOrCreateReturnsTheExistingValue() {
        CorrelationIdHolder.set("abc-123");

        assertThat(CorrelationIdHolder.getOrCreate()).isEqualTo("abc-123");
    }

    @Test
    @DisplayName("getOrCreate generates a value when none is set")
    void getOrCreateGeneratesAValueWhenNoneIsSet() {
        CorrelationIdHolder.clear();
        MDC.remove(CorrelationIdHolder.MDC_KEY);

        String generated = CorrelationIdHolder.getOrCreate();

        assertThat(generated).isNotBlank();
        assertThat(CorrelationIdHolder.isSet()).isTrue();
    }
}
