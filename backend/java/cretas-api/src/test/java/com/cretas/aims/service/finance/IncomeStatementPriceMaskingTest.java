package com.cretas.aims.service.finance;

import com.cretas.aims.controller.finance.FinanceReportController;
import com.cretas.aims.dto.finance.report.BalanceSheetDTO;
import com.cretas.aims.dto.finance.report.IncomeStatementDTO;
import com.cretas.aims.entity.User;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.service.PermissionService;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class IncomeStatementPriceMaskingTest {
    private static final String FACTORY = "TEST";
    private static final long READER = 42L;

    private final IncomeStatementService reports = mock(IncomeStatementService.class);
    private final PermissionService permissions = mock(PermissionService.class);
    private final UserRepository users = mock(UserRepository.class);
    private final IncomeStatementDTO report = fixture();

    @Test
    void financeReaderWithoutAmountPermissionGetsNullAmountsAndKeepsLineLabels() {
        var projected = response(false);
        assertThat(projected.getCostAdjustmentMessage()).isNull();

        assertThat(projected.getFactoryId()).isEqualTo(FACTORY);
        assertThat(projected.getStartMonth()).isEqualTo(10);
        assertThat(amounts(projected)).containsOnlyNulls();
        for (var lines : List.of(projected.getRevenues(), projected.getCosts(), projected.getExpenses())) {
            assertThat(lines).singleElement().satisfies(line -> {
                assertThat(line.getAccountCode()).isEqualTo("6001");
                assertThat(line.getAmount()).isNull();
            });
        }
        assertThat(report.getTotalRevenue()).isEqualByComparingTo(BigDecimal.TEN);
        assertThat(report.getRevenues().getFirst().getAmount()).isEqualByComparingTo(BigDecimal.TEN);
    }

    @Test
    void financeReaderWithAmountPermissionGetsTheOriginalAmounts() {
        var visible = response(true);
        assertThat(visible.getCostAdjustmentMessage()).isEqualTo("Adjusted in 2026-12");

        assertThat(amounts(visible)).containsExactly(
                BigDecimal.TEN, BigDecimal.ONE, BigDecimal.TEN, BigDecimal.ONE,
                BigDecimal.TEN, BigDecimal.ONE, BigDecimal.TEN);
        for (var lines : List.of(visible.getRevenues(), visible.getCosts(), visible.getExpenses())) {
            assertThat(lines).singleElement().satisfies(line ->
                    assertThat(line.getAmount()).isEqualByComparingTo(BigDecimal.TEN));
        }
    }

    private IncomeStatementDTO response(boolean canViewAmounts) {
        var user = new User();
        user.setId(READER);
        user.setFactoryId(FACTORY);
        user.setIsActive(true);
        when(users.findById(READER)).thenReturn(Optional.of(user));
        when(users.findByIdAndFactoryId(READER, FACTORY)).thenReturn(Optional.of(user));
        when(permissions.hasPermission(user, "finance:read")).thenReturn(true);
        when(permissions.hasPermission(user, PermissionService.STATEMENT_AMOUNT_VIEW_PERMISSION))
                .thenReturn(canViewAmounts);
        when(reports.generate(FACTORY, 2026, 10, 2026, 10, null)).thenReturn(report);

        var margins = mock(ShipmentSkuMarginService.class);
        when(margins.costAdjustmentMessage(FACTORY, java.time.LocalDate.of(2026,10,1),
                java.time.LocalDate.of(2026,10,31))).thenReturn("Adjusted in 2026-12");
        var controller = new FinanceReportController(null, reports, null, margins);
        ReflectionTestUtils.setField(controller, "statementAmountAccess", new StatementAmountAccess(permissions, users));
        var actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, READER, FACTORY, "finance_manager");
        try (var ignored = AuthenticatedActor.trustedAsyncScope(actor)) {
            return controller.incomeStatement(FACTORY, 2026, 10, 2026, 10).getBody().getData();
        }
    }

    private static BigDecimal[] amounts(IncomeStatementDTO dto) {
        return new BigDecimal[]{dto.getTotalRevenue(), dto.getTotalCost(), dto.getGrossProfit(),
                dto.getTotalExpense(), dto.getOperatingProfit(), dto.getIncomeTax(), dto.getNetProfit()};
    }

    private static IncomeStatementDTO fixture() {
        var line = BalanceSheetDTO.LineItem.builder()
                .accountCode("6001").accountName("收入").amount(BigDecimal.TEN).build();
        return IncomeStatementDTO.builder().factoryId(FACTORY)
                .startYear(2026).startMonth(10).endYear(2026).endMonth(10)
                .revenues(List.of(line)).costs(List.of(line)).expenses(List.of(line))
                .totalRevenue(BigDecimal.TEN).totalCost(BigDecimal.ONE).grossProfit(BigDecimal.TEN)
                .totalExpense(BigDecimal.ONE).operatingProfit(BigDecimal.TEN)
                .incomeTax(BigDecimal.ONE).netProfit(BigDecimal.TEN).build();
    }
}
