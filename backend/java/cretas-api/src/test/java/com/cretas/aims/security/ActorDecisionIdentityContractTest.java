package com.cretas.aims.security;

import com.cretas.aims.dto.user.UserDTO;
import com.cretas.aims.dto.ai.IntentExecuteResponse;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.enums.DataScope;
import com.cretas.aims.repository.RoleDefinitionRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.service.MobileService;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.execution.IntentTurnSharedSteps;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import java.util.Map;
import java.util.Optional;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ActorDecisionIdentityContractTest {
    @Test
    void missingActorOrFactoryRejectsBeforeAnyUserLookup() {
        var users = mock(UserRepository.class);
        var withoutFactory = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 7L, null, "user");

        for (var actor : new AuthenticatedActor[]{null, withoutFactory}) {
            assertThat(ActorIdentityGuard.resolveFactoryUser(users, 7L, actor)).isEmpty();
            try (var ignored = AuthenticatedActor.trustedAsyncScope(actor)) {
                assertThat(ActorIdentityGuard.resolveFactoryUser(users, 7L)).isEmpty();
            }
        }
        verifyNoInteractions(users);
    }

    @Test
    void blankFactoryIdentityCannotResolveAUser() {
        var users = mock(UserRepository.class);
        when(users.findById(7L)).thenReturn(Optional.of(new User()));
        when(users.findByIdAndFactoryId(eq(7L), anyString())).thenReturn(Optional.of(new User()));
        for (String factoryId : new String[]{"", "  "}) {
            var actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 7L, factoryId, "user");
            assertThat(ActorIdentityGuard.resolveFactoryUser(users, 7L, actor)).isEmpty();
            try (var ignored = AuthenticatedActor.trustedAsyncScope(actor)) {
                assertThat(ActorIdentityGuard.resolveFactoryUser(users, 7L)).isEmpty();
            }
        }
        verify(users, never()).findByIdAndFactoryId(anyLong(), anyString());
    }

    @Test
    void decisionsUseTypedFactoryIdentityAndNeverBorrowAPlatformOrOtherFactoryUser() {
        var users = mock(UserRepository.class);
        var roles = mock(RoleDefinitionRepository.class);
        var permissions = mock(PermissionService.class);
        var mobile = mock(MobileService.class);
        var dto = mock(UserDTO.class);
        when(dto.getId()).thenReturn(7L);
        when(mobile.getUserFromToken(anyString())).thenReturn(dto);
        var user = new User();
        user.setId(7L);
        user.setFactoryId("F001");
        user.setRoleCode("factory_super_admin");
        when(users.findById(7L)).thenReturn(Optional.of(user));
        when(users.findByIdAndFactoryId(7L, "F001")).thenReturn(Optional.of(user));
        when(permissions.hasPermission(eq(user), anyString())).thenReturn(true);
        when(permissions.hasConfiguredPermission(eq(user), anyString(), any())).thenReturn(true);
        var scope = new DataScopeResolver(users, roles);
        var mask = new PriceMaskResolver(mobile, users, permissions);
        var advice = new PriceFieldResponseAdvice();
        ReflectionTestUtils.setField(advice, "userRepository", users);
        ReflectionTestUtils.setField(advice, "permissionService", permissions);
        var platform = new AuthenticatedActor(AuthenticatedActorType.PLATFORM_ADMIN, 7L, "PLATFORM", "auditor");
        var factory = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 7L, "F001", "factory_super_admin");
        var other = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 7L, "F002", "factory_super_admin");
        try (var ignored = AuthenticatedActor.trustedAsyncScope(platform)) {
            assertThat(scope.resolve(7L)).isNull();
            assertThat(mask.shouldMaskPrice("Bearer t")).isTrue();
            assertThat(advice.showsSpec(7L, PriceSensitive.PURCHASE)).isFalse();
            assertThat(advice.seesFinanceFigures(7L)).isFalse();
            assertThat(((Map<?, ?>) advice.maskedViewFor(Map.of("unitPrice", 42), 7L)).get("unitPrice")).isNull();
            var response = IntentExecuteResponse.builder().resultData(Map.of("unitPrice", 42)).build();
            assertThat(IntentTurnSharedSteps.applyCallerPriceView(advice, response, 7L)).isTrue();
            assertThat(((Map<?, ?>) response.getResultData()).get("unitPrice")).isNull();
        }
        try (var ignored = AuthenticatedActor.trustedAsyncScope(other)) {
            assertThat(scope.resolve(7L)).isNull();
            assertThat(mask.shouldMaskPrice("Bearer t")).isTrue();
            assertThat(advice.showsSpec(7L, PriceSensitive.PURCHASE)).isFalse();
        }
        try (var ignored = AuthenticatedActor.trustedAsyncScope(factory)) {
            assertThat(scope.resolve(7L).getScope()).isEqualTo(DataScope.ALL);
            assertThat(mask.shouldMaskPrice("Bearer t")).isFalse();
            assertThat(advice.showsSpec(7L, PriceSensitive.PURCHASE)).isTrue();
            assertThat(advice.seesFinanceFigures(7L)).isTrue();
            var response = IntentExecuteResponse.builder().resultData(Map.of("unitPrice", 42)).build();
            assertThat(IntentTurnSharedSteps.applyCallerPriceView(advice, response, 7L)).isTrue();
            assertThat(((Map<?, ?>) response.getResultData()).get("unitPrice")).isEqualTo(42);
        }
        assertThat(scope.resolve(7L)).isNull();
        assertThat(mask.shouldMaskPrice("Bearer t")).isTrue();
        assertThat(advice.showsSpec(7L, PriceSensitive.PURCHASE)).isFalse();
        scope.assertActorCanAccess("F001", 99L,
                new AuthenticatedActor(AuthenticatedActorType.PLATFORM_ADMIN, 7L, "PLATFORM", "platform_admin"));
    }
}
