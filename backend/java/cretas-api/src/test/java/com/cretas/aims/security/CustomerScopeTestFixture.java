package com.cretas.aims.security;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Unrestricted customer scope for tests of unrelated tool behavior. */
public final class CustomerScopeTestFixture {
    private CustomerScopeTestFixture() {}
    public static BusinessRowScope unrestricted() {
        BusinessRowScope scope = mock(BusinessRowScope.class);
        lenient().when(scope.recordAccessForExecution(anyString(), any(), any()))
                .thenReturn(new BusinessRowScope.RecordAccess(null, "sales", true));
        return scope;
    }
}
