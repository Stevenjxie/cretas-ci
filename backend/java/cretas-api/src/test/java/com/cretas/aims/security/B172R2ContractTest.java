package com.cretas.aims.security;

import com.cretas.aims.controller.OutsourceOrderController;
import com.cretas.aims.dto.outsource.OutsourceDtos.*;
import com.cretas.aims.service.outsource.OutsourceOrderExport;
import com.cretas.aims.service.outsource.OutsourceService;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageImpl;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import java.math.BigDecimal;
import java.util.List;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.junit.jupiter.api.Assertions.assertAll;

class B172R2ContractTest {
    @Test void detailAndProcessLinksMaskAllPrices() throws Exception {
        var service = mock(OutsourceService.class);
        var price = new BigDecimal("12.34");
        var line = new LineView("line", 1, null, null, null, null, null, null, null, null, null, BigDecimal.TEN, price, BigDecimal.ONE, null, null, null, null, null, price, null, null);
        var balance = new BalanceView("line", "batch", null, null, null, null, null, BigDecimal.ONE, BigDecimal.ONE, null, price);
        var movement = new MovementView("m", "line", null, null, null, null, null, null, null, null, BigDecimal.ONE, null, null, price, price, null, null, null, null, null);
        var detail = new OrderDetail("id", "ORDER", "s", "supplier", "DRAFT", null, null, null, null, null, null, price, List.of(line), List.of(balance), List.of(movement));
        when(service.detail("F001", "id")).thenReturn(detail);
        when(service.release("F001", "id", 7L)).thenReturn(detail);
        when(service.processLinks("F001", "plan")).thenReturn(List.of(new ProcessLink(1L, "plan", "id", "ORDER", "DRAFT", "s", "supplier", "line", "DRAFT", BigDecimal.TEN, BigDecimal.ONE, price)));
        var resolver = mock(PriceMaskResolver.class);
        when(resolver.shouldMaskPrice(any())).thenReturn(true);
        when(resolver.shouldMaskPrice("Bearer allowed")).thenReturn(false);
        var controller = new OutsourceOrderController(service, mock(OutsourceOrderExport.class));
        ReflectionTestUtils.setField(controller, "priceMaskResolver", resolver);
        var mvc = MockMvcBuilders.standaloneSetup(controller).build();
        String root = "/api/mobile/F001/outsource-orders";
        var checks = new java.util.ArrayList<org.junit.jupiter.api.function.Executable>();
        for (String field : List.of("lines[0].unitFee", "balances[0].unitPrice", "movements[0].unitCost", "movements[0].amount")) {
            checks.add(() -> mvc.perform(get(root + "/id").header("Authorization", "Bearer denied")).andExpect(jsonPath("$.data." + field).value(org.hamcrest.Matchers.nullValue())));
            checks.add(() -> mvc.perform(get(root + "/id").header("Authorization", "Bearer allowed")).andExpect(jsonPath("$.data." + field).value(12.34)));
        }
        checks.add(() -> mvc.perform(get(root + "/process-links").param("productionPlanId", "plan").header("Authorization", "Bearer denied")).andExpect(jsonPath("$.data[0].feeAmount").value(org.hamcrest.Matchers.nullValue())));
        checks.add(() -> mvc.perform(get(root + "/process-links").param("productionPlanId", "plan").header("Authorization", "Bearer allowed")).andExpect(jsonPath("$.data[0].feeAmount").value(12.34)));
        checks.add(() -> mvc.perform(post(root + "/id/release").requestAttr("userId", 7L).header("Authorization", "Bearer denied")).andExpect(jsonPath("$.data.lines[0].unitFee").value(org.hamcrest.Matchers.nullValue())));
        checks.add(() -> mvc.perform(post(root + "/id/release").requestAttr("userId", 7L).header("Authorization", "Bearer allowed")).andExpect(jsonPath("$.data.lines[0].unitFee").value(12.34)));
        assertAll(checks);
        mvc.perform(get(root + "/id").header("Authorization", "Bearer denied")).andExpect(jsonPath("$.data.lines[0].taxRate").value(1));
    }
    @Test void outsourceListAndDetailMaskFees() throws Exception {
        var service = mock(OutsourceService.class);
        var fee = new BigDecimal("1234.56");
        var summary = new OrderSummary("id", "ORDER", "s", "supplier", "DRAFT", null, 1, null, null, null, fee, null);
        var line = new LineView("line", 1, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, new BigDecimal("2345.67"), null, null);
        var detail = new OrderDetail("id", "ORDER", "s", "supplier", "DRAFT", null, null, null, null, null, null, fee, List.of(line), List.of(), List.of());
        when(service.list(anyString(), any(), any(), any(), anyInt(), anyInt())).thenReturn(new PageImpl<>(List.of(summary)));
        when(service.detail(anyString(), eq("id"))).thenReturn(detail);
        var resolver = mock(PriceMaskResolver.class);
        when(resolver.shouldMaskPrice(any())).thenReturn(true);
        when(resolver.shouldMaskPrice("Bearer allowed")).thenReturn(false);
        var controller = new OutsourceOrderController(service, mock(OutsourceOrderExport.class));
        ReflectionTestUtils.setField(controller, "priceMaskResolver", resolver);
        var mvc = MockMvcBuilders.standaloneSetup(controller).build();
        for (String path : List.of("", "/id")) {
            String url = "/api/mobile/F001/outsource-orders" + path;
            assertThat(mvc.perform(get(url).header("Authorization", "Bearer allowed")).andReturn().getResponse().getContentAsString()).contains("1234.56");
            assertThat(mvc.perform(get(url).header("Authorization", "Bearer denied")).andReturn().getResponse().getContentAsString()).doesNotContain("1234.56");
            if (!path.isEmpty()) {
                assertThat(mvc.perform(get(url).header("Authorization", "Bearer allowed")).andReturn().getResponse().getContentAsString()).contains("2345.67");
                assertThat(mvc.perform(get(url).header("Authorization", "Bearer denied")).andReturn().getResponse().getContentAsString()).doesNotContain("2345.67");
            }
            var other = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 7L, "F002", "cashier");
            assertThat(mvc.perform(get(url).header("Authorization", "Bearer allowed").requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, other)).andReturn().getResponse().getContentAsString()).doesNotContain("1234.56");
            if (!path.isEmpty()) assertThat(mvc.perform(get(url).header("Authorization", "Bearer allowed").requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, other)).andReturn().getResponse().getContentAsString()).doesNotContain("2345.67");
        }
    }

    @Test void platformFactoryViewUsesSameResolverAsExport() throws Exception {
        var service = mock(OutsourceService.class);
        var fee = new BigDecimal("1234.56");
        when(service.list(anyString(), any(), any(), any(), anyInt(), anyInt())).thenReturn(new PageImpl<>(List.of(
                new OrderSummary("id", "ORDER", "s", "supplier", "DRAFT", null, 1, null, null, null, fee, null))));
        var controller = new OutsourceOrderController(service, mock(OutsourceOrderExport.class));
        ReflectionTestUtils.setField(controller, "priceMaskResolver", new PriceMaskResolver(null, null, null));
        var mvc = MockMvcBuilders.standaloneSetup(controller).build();
        var platform = new AuthenticatedActor(AuthenticatedActorType.PLATFORM_ADMIN, 7L, null, "platform_admin");
        var response = mvc.perform(get("/api/mobile/F001/outsource-orders").header("Authorization", "Bearer anything")
                .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, platform)
                .requestAttr(PlatformFactoryViewReadPolicy.REQUEST_ATTRIBUTE, true)).andReturn().getResponse();
        assertThat(response.getContentAsString()).doesNotContain("1234.56");
    }
}
