package com.cretas.aims.security;

import com.cretas.aims.entity.User;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.service.PermissionService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.MediaType;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.mock.web.MockHttpServletRequest;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PriceFieldResponseAdviceUploadWordsContractTest {
    @Mock private PermissionService permissionService;
    @Mock private UserRepository userRepository;
    @InjectMocks private PriceFieldResponseAdvice advice;

    @BeforeEach
    @AfterEach
    void clearContext() {
        PriceSensitiveContext.clear();
    }

    @ParameterizedTest
    @CsvSource({
            "cashier,finance:ar_ap_amount:view", "sales_manager,finance:read", "viewer,none"
    })
    void uploadWordsDoNotChangeMapPermissions(String role, String permission) {
        var request = new MockHttpServletRequest();
        request.setAttribute("userId", 10L);
        request.setAttribute(AuthenticatedActor.REQUEST_ATTRIBUTE,
                new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 10L, "F006", null));
        User user = new User();
        user.setId(10L);
        user.setFactoryId("F006");
        when(userRepository.findByIdAndFactoryId(10L, "F006")).thenReturn(Optional.of(user));
        user.setRoleCode(role);
        if (!"none".equals(permission)) {
            lenient().when(permissionService.hasPermission(user, permission)).thenReturn(true);
        }
        var expected = new LinkedHashMap<String, Object>(Map.of(
                "应收", 100, "应付", 50, "销售额", 100, "实付", 60, "总额", 120));
        var response = new LinkedHashMap<>(expected);
        response.put("成本", 45);
        expected.put("成本", null);
        Object result = advice.beforeBodyWrite(response, null, MediaType.APPLICATION_JSON, null,
                new ServletServerHttpRequest(request), null);
        assertEquals(expected, result);
    }
}
