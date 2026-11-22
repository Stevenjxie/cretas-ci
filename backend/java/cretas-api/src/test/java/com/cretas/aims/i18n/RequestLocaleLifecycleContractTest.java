package com.cretas.aims.i18n;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RequestLocaleLifecycleContractTest {
    private final FactoryLocaleResolver resolver = mock(FactoryLocaleResolver.class);
    private final RequestLocaleInterceptor interceptor = new RequestLocaleInterceptor(resolver);
    private final MockHttpServletRequest request = new MockHttpServletRequest();
    private final MockHttpServletResponse response = new MockHttpServletResponse();

    @Test
    void clearsServletThreadAfterSynchronousCompletion() {
        startRequest();
        interceptor.afterCompletion(request, response, this, null);

        assertThat(RequestLocaleContext.isBound()).isFalse();
    }

    @Test
    void clearsServletThreadOnAsyncHandoffAndKeepsSnapshotForRedispatch() {
        startRequest();
        interceptor.afterConcurrentHandlingStarted(request, response, this);
        assertThat(RequestLocaleContext.isBound()).isFalse();

        try {
            interceptor.preHandle(request, response, this);
            assertThat(RequestLocaleContext.currentLanguage()).isEqualTo("it-IT");
            verify(resolver).resolve("it-IT", null, null);
        } finally {
            interceptor.afterCompletion(request, response, this, null);
        }
        assertThat(RequestLocaleContext.isBound()).isFalse();
    }

    private void startRequest() {
        request.addHeader(HttpHeaders.ACCEPT_LANGUAGE, "it-IT");
        when(resolver.resolve("it-IT", null, null)).thenReturn("it-IT");
        interceptor.preHandle(request, response, this);
        assertThat(RequestLocaleContext.currentLanguage()).isEqualTo("it-IT");
    }
}
