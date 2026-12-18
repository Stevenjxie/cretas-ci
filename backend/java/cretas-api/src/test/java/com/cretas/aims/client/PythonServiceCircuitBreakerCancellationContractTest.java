package com.cretas.aims.client;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;

class PythonServiceCircuitBreakerCancellationContractTest {
    @Test
    void cancellationReleasesOnlyItsOwnHalfOpenGeneration() {
        var breaker = new PythonServiceCircuitBreaker();
        ReflectionTestUtils.setField(breaker, "failureThreshold", 5);
        ReflectionTestUtils.setField(breaker, "openDurationMs", 0L);
        ReflectionTestUtils.setField(breaker, "halfOpenMaxCalls", 1);
        var admittedWhileClosed = breaker.acquireCallPermit();
        for (int i = 0; i < 5; i++) breaker.recordFailure();

        var firstProbe = breaker.acquireCallPermit();
        assertThat(firstProbe).isNotNull();
        assertThat(breaker.acquireCallPermit()).isNull();
        breaker.releaseNeutral(admittedWhileClosed);
        assertThat(breaker.acquireCallPermit()).isNull();

        breaker.recordFailure();
        var currentProbe = breaker.acquireCallPermit();
        assertThat(currentProbe).isNotNull();
        breaker.releaseNeutral(firstProbe);
        assertThat(breaker.acquireCallPermit()).isNull();

        breaker.releaseNeutral(currentProbe);
        assertThat(breaker.acquireCallPermit()).isNotNull();
        assertThat(breaker.getMetrics()).containsEntry("totalFailures", 6L).containsEntry("totalRequests", 6L);
    }
}
