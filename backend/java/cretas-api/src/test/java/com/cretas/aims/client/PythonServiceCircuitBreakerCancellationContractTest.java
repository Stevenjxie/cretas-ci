package com.cretas.aims.client;

import com.cretas.aims.config.smartbi.PythonSmartBIConfig;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.Call;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PythonServiceCircuitBreakerCancellationContractTest {
    @ParameterizedTest
    @ValueSource(strings = {"newCall", "attach"})
    void setupFailureReleasesHalfOpenProbeWithoutCountingTransportFailure(String step) {
        var breaker = new PythonServiceCircuitBreaker();
        ReflectionTestUtils.setField(breaker, "failureThreshold", 1);
        ReflectionTestUtils.setField(breaker, "openDurationMs", 0L);
        ReflectionTestUtils.setField(breaker, "halfOpenMaxCalls", 1);
        breaker.recordFailure();

        var failure = new IllegalStateException(step);
        var http = new OkHttpClient.Builder().eventListenerFactory(call -> {
            if (step.equals("newCall")) throw failure;
            return okhttp3.EventListener.NONE;
        }).build();
        var cancellation = new HttpCallCancellation() {
            Call attached;

            @Override
            public void attach(Call call) {
                super.attach(call);
                attached = call;
                throw failure;
            }
        };
        var client = new PythonSmartBIClient(new PythonSmartBIConfig(), http,
                new ObjectMapper(), breaker, "test-only");
        var request = new PythonSmartBIClient.GeneralAnalysisCall(
                "query", null, null, null, null, false, null, false, null);
        var actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 1L, "F006", "operator");
        try (var ignored = AuthenticatedActor.trustedAsyncScope(actor)) {
            PythonSmartBIClient.withGeneralAnalysisCancellation(cancellation, () -> {
                assertThatThrownBy(() -> client.streamGeneralAnalysisForScopedRead(
                        "F006", request, event -> {})).isSameAs(failure);
                return null;
            });
        }

        assertThat(breaker.acquireCallPermit()).isNotNull();
        assertThat(breaker.acquireCallPermit()).isNull();
        assertThat(breaker.getMetrics()).containsEntry("totalFailures", 1L).containsEntry("totalRequests", 1L);
        if (step.equals("attach")) {
            cancellation.cancel();
            assertThat(cancellation.attached.isCanceled()).isFalse();
        }
    }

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
