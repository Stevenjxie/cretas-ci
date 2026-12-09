package com.cretas.aims.security;

import com.cretas.aims.controller.OutsourceOrderController;
import com.cretas.aims.controller.finance.ArPostingPendingController;
import com.cretas.aims.dto.outsource.OutsourceDtos.OrderSummary;
import com.cretas.aims.entity.finance.ArPostingPending;
import com.cretas.aims.entity.finance.ArPostingPendingStatus;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.enums.DataScope;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.service.finance.ArPostingPendingService;
import com.cretas.aims.service.outsource.OutsourceOrderExport;
import com.cretas.aims.service.outsource.OutsourceService;
import com.cretas.aims.utils.ExcelUtil;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageImpl;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.test.util.ReflectionTestUtils;
import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

class B172PriceExposureContractTest {
    @Test void pendingAmountIsHiddenForUnresolvedAuthenticatedUser() throws Exception {
        var service = mock(ArPostingPendingService.class);
        var row = new ArPostingPending();
        row.setAmount(new BigDecimal("1234.56"));
        when(service.list(eq("F001"), any(), anyInt(), anyInt())).thenReturn(new PageImpl<>(List.of(row)));
        var mvc = MockMvcBuilders.standaloneSetup(new ArPostingPendingController(service))
                .setControllerAdvice(new PriceFieldResponseAdvice()).build();
        var response = mvc.perform(get("/api/mobile/F001/finance/ar-posting-pending").requestAttr("userId", 7L))
                .andReturn().getResponse();
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getContentAsString()).doesNotContain("1234.56");
        assertThat(row.getAmount()).isEqualByComparingTo("1234.56");
    }

    @Test void pendingAmountFollowsFactoryBoundLedgerDecision() throws Exception {
        var service = mock(ArPostingPendingService.class);
        var row = new ArPostingPending();
        row.setAmount(new BigDecimal("1234.56"));
        when(service.list(anyString(), any(), anyInt(), anyInt())).thenReturn(new PageImpl<>(List.of(row)));
        var access = mock(ArApAmountAccess.class);
        when(access.current("F001")).thenReturn(new ArApAmountAccess.Decision("F001", null, ArApAmountAccess.Scope.FACTORY, List.of()));
        when(access.current("F002")).thenReturn(new ArApAmountAccess.Decision("F002", null, ArApAmountAccess.Scope.DENIED, List.of()));
        var controller = new ArPostingPendingController(service);
        ReflectionTestUtils.setField(controller, "amountAccess", access);
        var mvc = MockMvcBuilders.standaloneSetup(controller).build();
        var allowed = mvc.perform(get("/api/mobile/F001/finance/ar-posting-pending")).andReturn().getResponse();
        var denied = mvc.perform(get("/api/mobile/F002/finance/ar-posting-pending")).andReturn().getResponse();
        assertThat(allowed.getStatus()).isEqualTo(200);
        assertThat(allowed.getContentAsString()).contains("1234.56");
        assertThat(denied.getStatus()).isEqualTo(200);
        assertThat(denied.getContentAsString()).doesNotContain("1234.56");
    }

    @Test void ledgerDecisionRejectsOtherFactoryAndMissingGrant() {
        var prices = mock(PriceVisibility.class);
        var users = mock(UserRepository.class);
        var scopes = mock(DataScopeResolver.class);
        var user = mock(User.class);
        when(user.getIsActive()).thenReturn(true);
        when(user.getRoleCode()).thenReturn("finance_manager");
        when(users.findByIdAndFactoryId(7L, "F001")).thenReturn(Optional.of(user));
        when(prices.canViewArApAmounts(user, false)).thenReturn(true);
        when(scopes.resolveForLedger(user)).thenReturn(DataScopeContext.builder().scope(DataScope.ALL).build());
        var access = new ArApAmountAccess(prices, users, scopes);
        var actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 7L, "F001", "finance_manager");
        assertThat(access.forActor("F001", actor).visible()).isTrue();
        assertThat(access.forActor("F002", actor).visible()).isFalse();
        when(prices.canViewArApAmounts(user, false)).thenReturn(false);
        assertThat(access.forActor("F001", actor).visible()).isFalse();
    }

    @Test void exportDoesNotExposeFeeWithoutPricePermission() throws Exception {
        var service = mock(OutsourceService.class);
        var order = new OrderSummary("id", "ORDER-1", "s", "supplier", "DRAFT", null, 1,
                BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, new BigDecimal("1234.56"), null);
        when(service.list(eq("F001"), any(), any(), any(), eq(1), anyInt()))
                .thenReturn(new PageImpl<>(List.of(order)));
        var exporter = new OutsourceOrderExport(service, new ExcelUtil());
        var controller = new OutsourceOrderController(service, exporter);
        var resolver = mock(PriceMaskResolver.class);
        when(resolver.shouldMaskPrice(any())).thenReturn(true);
        when(resolver.shouldMaskPrice(isNull())).thenReturn(true);
        when(resolver.shouldMaskPrice("Bearer permitted")).thenReturn(false);
        ReflectionTestUtils.setField(controller, "priceMaskResolver", resolver);
        var mvc = MockMvcBuilders.standaloneSetup(controller).build();
        var response = mvc.perform(get("/api/mobile/F001/outsource-orders/export"))
                .andReturn().getResponse();
        assertThat(response.getStatus()).isEqualTo(200);
        try (var workbook = WorkbookFactory.create(new ByteArrayInputStream(response.getContentAsByteArray()))) {
            var row = workbook.getSheetAt(0).getRow(1);
            assertThat(row.getCell(0).getStringCellValue()).isEqualTo("ORDER-1");
            assertThat(row.getCell(7) == null ? "" : row.getCell(7).toString()).doesNotContain("1234.56");
        }
        var permitted = mvc.perform(get("/api/mobile/F001/outsource-orders/export")
                .header("Authorization", "Bearer permitted")).andReturn().getResponse();
        assertThat(permitted.getStatus()).isEqualTo(200);
        try (var workbook = WorkbookFactory.create(new ByteArrayInputStream(permitted.getContentAsByteArray()))) {
            assertThat(workbook.getSheetAt(0).getRow(1).getCell(7).toString()).isEqualTo("1234.56");
        }
    }
}
