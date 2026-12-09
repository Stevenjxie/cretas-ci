package com.cretas.aims.security;

import com.cretas.aims.controller.finance.ArPostingPendingController;
import com.cretas.aims.entity.finance.ArPostingPending;
import com.cretas.aims.entity.finance.ArPostingPendingStatus;
import com.cretas.aims.service.finance.ArPostingPendingService;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageImpl;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import java.math.BigDecimal;
import java.util.List;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class ArPostingPendingMaskContractTest {
    @Test
    void httpMasksDeniedAndPlatformButShowsAuthorizedFactoryActor() throws Exception {
        var service = mock(ArPostingPendingService.class);
        var access = mock(ArApAmountAccess.class);
        var row = new ArPostingPending();
        row.setAmount(new BigDecimal("123.45"));
        row.setFailureReason("amount 123.45 failed");
        when(service.list("F1", ArPostingPendingStatus.PENDING, 1, 20)).thenReturn(new PageImpl<>(List.of(row)));
        var mvc = MockMvcBuilders.standaloneSetup(new ArPostingPendingController(service, access)).build();
        var factory = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 1L, "F1", "finance_manager");
        var platform = new AuthenticatedActor(AuthenticatedActorType.PLATFORM_ADMIN, 2L, null, "platform_admin");
        var url = "/api/mobile/F1/finance/ar-posting-pending";
        when(access.current("F1")).thenReturn(new ArApAmountAccess.Decision("F1", factory, ArApAmountAccess.Scope.DENIED, List.of()));
        mvc.perform(get(url).requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, factory)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.content[0].amount").doesNotExist())
                .andExpect(jsonPath("$.data.content[0].failureReason").value("挂账失败，请联系财务处理"));
        when(access.current("F1")).thenReturn(new ArApAmountAccess.Decision("F1", factory, ArApAmountAccess.Scope.FACTORY, List.of()));
        mvc.perform(get(url).requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, factory)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.content[0].amount").value(123.45))
                .andExpect(jsonPath("$.data.content[0].failureReason").value("amount 123.45 failed"));
        mvc.perform(get(url).requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, platform)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.content[0].amount").doesNotExist())
                .andExpect(jsonPath("$.data.content[0].failureReason").value("挂账失败，请联系财务处理"));
    }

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
