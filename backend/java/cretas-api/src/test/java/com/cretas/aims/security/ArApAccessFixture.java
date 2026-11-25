package com.cretas.aims.security;

import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.function.Function;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;

public final class ArApAccessFixture {
    private ArApAccessFixture() {}

    public static void use(Object target, Function<String, List<Long>> owners) {
        var access = mock(ArApAmountAccess.class);
        lenient().when(access.current(anyString())).thenAnswer(invocation -> {
            String factory = invocation.getArgument(0);
            var ids = owners.apply(factory);
            return new ArApAmountAccess.Decision(factory, null,
                    ids == null ? ArApAmountAccess.Scope.FACTORY : ArApAmountAccess.Scope.OWNERS,
                    ids == null ? List.of() : ids);
        });
        ReflectionTestUtils.setField(target, "amountAccess", access);
    }
}
