package com.cretas.aims.controller;

import com.cretas.aims.aspect.RateLimitAspect;
import com.cretas.aims.dto.MobileDTO;
import com.cretas.aims.exception.GlobalExceptionHandler;
import com.cretas.aims.service.MobileService;
import com.cretas.aims.utils.CookieAuthHelper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class MobileLoginRateLimitContractTest {

    private MockMvc mvc;

    @BeforeEach
    void setup() {
        MobileService mobileService = mock(MobileService.class);
        when(mobileService.unifiedLogin(any())).thenAnswer(call -> MobileDTO.LoginResponse.builder()
                .username(call.<MobileDTO.LoginRequest>getArgument(0).getUsername())
                .token("test-session")
                .build());
        var controller = new MobileController(mobileService, null, mock(CookieAuthHelper.class), null);
        var proxy = new AspectJProxyFactory(controller);
        proxy.setProxyTargetClass(true);
        proxy.addAspect(new RateLimitAspect("127.0.0.1,192.0.2.10"));
        MobileController proxiedController = proxy.getProxy();
        mvc = MockMvcBuilders.standaloneSetup(proxiedController)
                .setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    @Test
    void configuredGatewayKeepsIndependentClientBuckets() throws Exception {
        for (int attempt = 1; attempt <= 30; attempt++) {
            login("employee-" + attempt, "198.51.100.1, 192.0.2.10").andExpect(status().isOk());
        }
        login("employee-extra", "198.51.100.1, 192.0.2.10")
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.message").value("登录请求过于频繁，请稍后再试"));
        login("employee-other", "198.51.100.2, 192.0.2.10").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.token").value("test-session"));
    }

    @Test
    void clientsBehindAnUnlistedIntermediaryShareItsBudget() throws Exception {
        String firstNetwork = ", 198.51.100.14, 192.0.2.10";
        for (int client = 1; client <= 30; client++) {
            login("office-employee-" + client, "203.0.113." + client + firstNetwork)
                    .andExpect(status().isOk());
        }
        login("office-employee-extra", "203.0.113.31" + firstNetwork)
                .andExpect(status().isTooManyRequests());
        login("another-office", "203.0.113.32, 198.51.100.15, 192.0.2.10").andExpect(status().isOk());
    }

    @Test
    void spoofedLeftmostForwardedEntriesDoNotEscapeTheRealClientBudget() throws Exception {
        // One client (198.51.100.20) rotates a forged leftmost X-Forwarded-For entry; the trusted
        // gateway 192.0.2.10 appends the real socket peer. The limiter must key on that real hop.
        String appendedByGateways = ", 198.51.100.20, 192.0.2.10";
        for (int attempt = 1; attempt <= 30; attempt++) {
            login("rotating-name-" + attempt, "203.0.113." + attempt + appendedByGateways)
                    .andExpect(status().isOk());
        }
        login("rotating-name-extra", "203.0.113.99" + appendedByGateways)
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.message").value("登录请求过于频繁，请稍后再试"));
        login("honest-client", "198.51.100.21, 192.0.2.10").andExpect(status().isOk());
    }

    @Test
    void accountHasOneBudgetAcrossTrustedGatewayConnections() throws Exception {
        for (int request = 1; request <= 8; request++) {
            login("sample-employee", "198.51.100.10, 192.0.2.10").andExpect(status().isOk());
        }
        login("sample-employee", "198.51.100.11, 192.0.2.10")
                .andExpect(status().isTooManyRequests());
        login("another-employee", "198.51.100.11, 192.0.2.10").andExpect(status().isOk());
    }

    @Test
    void unicodeWhitespaceAndCompatibilityCharactersShareTheAccountBudget() throws Exception {
        for (String name : java.util.List.of("sample employee", "SAMPLE EMPLOYEE", " sample employee ",
                "sample\u00a0employee", "\u3000sample employee\u3000", "sample\u2003employee",
                "ＳＡＭＰＬＥ employee", "sample   employee")) {
            login(name, "198.51.100.10, 192.0.2.10").andExpect(status().isOk());
        }
        login("sample employee", "198.51.100.10, 192.0.2.10").andExpect(status().isTooManyRequests());
        login("another employee", "198.51.100.10, 192.0.2.10").andExpect(status().isOk());
    }

    private ResultActions login(String username, String forwardingChain) throws Exception {
        return mvc.perform(post("/api/mobile/auth/unified-login")
                .with(request -> {
                    request.setRemoteAddr("127.0.0.1");
                    return request;
                })
                .header("X-Forwarded-For", forwardingChain)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"username":"%s","password":"Sample-Password1","factoryId":"F001"}
                        """.formatted(username)));
    }
}
