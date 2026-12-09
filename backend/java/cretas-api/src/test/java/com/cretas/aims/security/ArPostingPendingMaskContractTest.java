package com.cretas.aims.security;

import com.cretas.aims.controller.finance.ArPostingPendingController;
import com.cretas.aims.entity.finance.ArPostingPending;
import com.cretas.aims.entity.finance.ArPostingPendingStatus;
import com.cretas.aims.service.finance.ArPostingPendingService;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageImpl;
import java.math.BigDecimal;
import java.util.List;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class ArPostingPendingMaskContractTest {
    @Test
    void masksAmountAndExceptionTextWithoutMutatingSource() {
        var service = mock(ArPostingPendingService.class);
        var access = mock(ArApAmountAccess.class);
        var row = new ArPostingPending();
        row.setAmount(new BigDecimal("123.45"));
        row.setFailureReason("amount 123.45 failed");
        when(service.list("F1", ArPostingPendingStatus.PENDING, 1, 20)).thenReturn(new PageImpl<>(List.of(row)));
        when(access.current("F1")).thenReturn(new ArApAmountAccess.Decision("F1", null, ArApAmountAccess.Scope.DENIED, List.of()));
        var controller = new ArPostingPendingController(service, access);
        var hidden = controller.list("F1", ArPostingPendingStatus.PENDING, 1, 20).getData().getContent().get(0);
        assertThat(hidden.getAmount()).isNull();
        assertThat(hidden.getFailureReason()).doesNotContain("123").doesNotContainPattern("[0-9]");
        assertThat(row.getAmount()).isEqualByComparingTo("123.45");
        when(access.current("F1")).thenReturn(new ArApAmountAccess.Decision("F1", null, ArApAmountAccess.Scope.FACTORY, List.of()));
        var shown = controller.list("F1", ArPostingPendingStatus.PENDING, 1, 20).getData().getContent().get(0);
        assertThat(shown.getAmount()).isEqualByComparingTo("123.45");
        assertThat(shown.getFailureReason()).isEqualTo("amount 123.45 failed");
    }
}
