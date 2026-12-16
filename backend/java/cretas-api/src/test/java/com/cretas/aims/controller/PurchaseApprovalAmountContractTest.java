package com.cretas.aims.controller;

import com.cretas.aims.config.PermissionInterceptor;
import com.cretas.aims.config.PriceSensitiveContextFilter;
import com.cretas.aims.controller.workflow.WorkflowInstanceController;
import com.cretas.aims.dto.user.UserDTO;
import com.cretas.aims.entity.Notification;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.inventory.PurchaseOrder;
import com.cretas.aims.entity.workflow.ApprovalWorkflowInstance;
import com.cretas.aims.i18n.NotificationText;
import com.cretas.aims.i18n.OutputMessages;
import com.cretas.aims.i18n.SupportedLocale;
import com.cretas.aims.repository.NotificationRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.inventory.PurchaseOrderRepository;
import com.cretas.aims.security.*;
import com.cretas.aims.service.MobileService;
import com.cretas.aims.service.canvas.ThresholdKeys;
import com.cretas.aims.service.canvas.ThresholdResolverService;
import com.cretas.aims.service.impl.PermissionServiceImpl;
import com.cretas.aims.service.workflow.WorkflowEngineService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.data.domain.PageImpl;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class PurchaseApprovalAmountContractTest {
    private static final String F = "B825";
    private static final List<String> APPROVAL_TITLES = List.of("采购单待审", "采购单待财审",
                "Purchase order awaiting approval", "Purchase order awaiting finance review",
                "Ordine di acquisto in attesa di approvazione", "Ordine di acquisto in attesa di revisione finanziaria");
    private static final String OLD = "PO-17 总额 ¥40,000.00";
    private final ObjectMapper json = new ObjectMapper();
    private final UserRepository users = mock(UserRepository.class);
    private final NotificationRepository rows = mock(NotificationRepository.class);
    private MockMvc mvc;
    private AuthenticatedActor actor;

    private void setup(String role, String configured) {
        var user = new User();
        user.setId(7L);
        user.setFactoryId(F);
        user.setRoleCode(role);
        user.setIsActive(true);
        actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 7L, F, role);
        when(users.findById(7L)).thenReturn(Optional.of(user));
        when(users.findByIdAndFactoryId(7L, F)).thenReturn(Optional.of(user));
        var mobile = mock(MobileService.class);
        var token = new UserDTO();
        token.setId(7L);
        when(mobile.getUserFromToken("viewer")).thenReturn(token);

        var config = mock(ThresholdResolverService.class);
        when(config.getString(F, ThresholdKeys.PROCUREMENT_PERMISSION_PURCHASE_PRICE_VIEW, null)).thenReturn(configured);
        var permissions = new PermissionServiceImpl();
        ReflectionTestUtils.setField(permissions, "thresholdResolver", config);
        var visibility = new PriceVisibility(permissions);
        var notices = new NotificationController(rows, users);
        ReflectionTestUtils.setField(notices, "priceVisibility", visibility);
        var engine = mock(WorkflowEngineService.class);
        var workflow = new WorkflowInstanceController(engine, null, users, mobile, null, null, null, null);
        ReflectionTestUtils.setField(workflow, "priceVisibility", visibility);
        var orders = mock(PurchaseOrderRepository.class);
        ReflectionTestUtils.setField(workflow, "purchaseOrderRepository", orders);
        var po = new PurchaseOrder();
        po.setId("p");
        po.setFactoryId(F);
        po.setOrderNumber("PO-17");
        po.setTotalAmount(new BigDecimal("40000"));
        po.setTaxAmount(new BigDecimal("4000"));
        when(orders.findAllById(any())).thenReturn(List.of(po));
        var instance = ApprovalWorkflowInstance.builder().id("i").factoryId(F).moduleCode("PURCHASE_ORDER")
                .businessEntityId("p").status(ApprovalWorkflowInstance.InstanceStatus.APPROVED).build();
        when(engine.findActedBy(eq(F), eq(7L), any())).thenReturn(new PageImpl<>(List.of(instance)));

        var advice = new PriceFieldResponseAdvice();
        ReflectionTestUtils.setField(advice, "permissionService", permissions);
        ReflectionTestUtils.setField(advice, "userRepository", users);
        mvc = MockMvcBuilders.standaloneSetup(workflow, notices)
                .setControllerAdvice(advice)
                .addFilters(new PriceSensitiveContextFilter())
                .addInterceptors(new PermissionInterceptor(permissions, users, json)).build();
    }

    private JsonNode read(String path) throws Exception {
        var response = mvc.perform((path.endsWith("/read") ? put("/api/mobile/" + F + path)
                        : get("/api/mobile/" + F + path)).header("Authorization", "Bearer viewer")
                        .requestAttr("userId", 7L).requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor))
                .andExpect(status().isOk()).andReturn().getResponse();
        return json.readTree(response.getContentAsByteArray()).required("data");
    }

    @ParameterizedTest
    @CsvSource({"procurement_manager,,true", "warehouse_manager,,false",
            "procurement_manager,warehouse_manager,false", "warehouse_manager,warehouse_manager,true"})
    void acted(String role, String configured, boolean visible) throws Exception {
        setup(role, configured);
        var dto = read("/workflow/instances/acted").required("content").required(0);
        assertThat(dto.required("businessSummary").asText())
                .isEqualTo(visible ? "PO-17 含税¥44000（税率10%） / 未税¥40000" : "PO-17");
        assertThat(dto.has("businessAmount") || dto.has("businessTaxAmount")).isFalse();
    }

    @ParameterizedTest
    @CsvSource({"procurement_manager,,true", "warehouse_manager,,false",
            "procurement_manager,warehouse_manager,false", "warehouse_manager,warehouse_manager,true"})
    void historical(String role, String configured, boolean visible) throws Exception {
        setup(role, configured);
        var row = Notification.builder().id(1L).factoryId(F).source("SYSTEM").targetRole(role).content(OLD).build();
        when(rows.findForUserUnreadFirst(eq(F), eq(7L), eq(role), any())).thenReturn(new PageImpl<>(List.of(row)));
        when(rows.findByFactoryIdAndId(F, 1L)).thenReturn(Optional.of(row));
        when(rows.save(row)).thenReturn(row);
        for (String lang : SupportedLocale.languages()) {
            for (String key : List.of("purchase.pendingApproval", "purchase.financeReview")) {
                row.setTitle(NotificationText.of(key).title(lang));
                assertThat(APPROVAL_TITLES).contains(row.getTitle());
                for (var result : List.of(read("/notifications").required("content").required(0),
                        read("/notifications/recent").required(0), read("/notifications/1"),
                        read("/notifications/1/read"))) {
                    String body = result.required("content").asText();
                    if (visible) assertThat(body).isEqualTo(OLD);
                    else assertThat(body).contains("PO-17", "按权限不显示").doesNotContain("40", "000", ".00");
                }
                assertThat(row.getContent()).isEqualTo(OLD);
            }
        }
        row.setTitle("通知文案暂不可用 [notification/purchase.financeReview.title] PO-17 / 40000");
        assertThat(read("/notifications/1").required("title").asText())
                .isEqualTo(visible ? row.getTitle() : "按权限不显示");
        row.setTitle("库存提醒");
        row.setContent("总额 ¥40,000.00");
        var unknown = read("/notifications/1");
        assertThat(unknown.required("title").asText()).isEqualTo("库存提醒");
        assertThat(unknown.required("content").asText()).isEqualTo(visible ? "总额 ¥40,000.00" : "总额 按权限不显示");
        assertThat(row.getContent()).isEqualTo("总额 ¥40,000.00");
        String scaled = "预计支出5万元，采购5万件、3千克";
        row.setContent(scaled);
        assertThat(read("/notifications/1").required("content").asText())
                .isEqualTo(visible ? scaled : "预计支出按权限不显示，采购5万件、3千克");
        assertThat(row.getContent()).isEqualTo(scaled);
        for (String plain : List.of("批次 12 共 300 箱", "合计 40,000 件", "库存充足")) {
            row.setContent(plain);
            assertThat(read("/notifications/1").required("content").asText()).isEqualTo(plain);
        }
        verify(rows, times(1)).save(row);
    }

    @Test
    void variantsAndRawFallbackArgumentsAreHiddenButOtherBroadcastsSurvive() throws Exception {
        setup("warehouse_manager", null);
        var row = Notification.builder().id(1L).factoryId(F).source("SYSTEM").content(OLD).build();
        when(rows.findByFactoryIdAndId(F, 1L)).thenReturn(Optional.of(row));
        for (String title : java.util.stream.Stream.concat(APPROVAL_TITLES.stream(), List.of(
                "通知文案暂不可用 [notification/purchase.pendingApproval.title]",
                "通知文案暂不可用 [notification/purchase.financeReview.title]").stream()).toList()) {
            row.setTitle(title + " / 40000");
            assertThat(read("/notifications/1").toString()).doesNotContain("40000", "40,000").contains("按权限不显示");
        }
        row.setTitle("采购单待审");
        for (String prefix : List.of("通知文案暂不可用", "Notification text temporarily unavailable",
                "Testo della notifica temporaneamente non disponibile")) {
            row.setContent(prefix + " PO-17 / 40000.00");
            assertThat(read("/notifications/1").required("content").asText()).isEqualTo("按权限不显示");
        }
        row.setTitle("unknown");
        row.setContent("通知文案暂不可用 [notification/purchase.pendingApproval.body] PO-17 / 40000.00");
        assertThat(read("/notifications/1").required("content").asText()).isEqualTo("按权限不显示");
        row.setTitle("库存提醒");
        row.setContent("剩余 40000 件");
        assertThat(read("/notifications/1").required("content").asText()).isEqualTo(row.getContent());
    }

    @Test
    void noPriceArgumentsEvenWhenOldCallerSuppliesThem() {
        for (String lang : SupportedLocale.languages()) {
            for (String key : List.of("purchase.pendingApproval", "purchase.financeReview")) {
                boolean finance = key.endsWith("financeReview");
                var message = finance ? NotificationText.of(key, "PO-17", "总金额 ¥40000", "40000")
                        : NotificationText.of(key, "PO-17", "ROLE", "NODE", "40000");
                for (String suffix : List.of(".title", ".body")) {
                    assertThat(OutputMessages.template(NotificationText.BUNDLE, lang, key + suffix))
                            .isNotBlank().doesNotContainPattern(finance ? "\\{(?!0\\})" : "\\{(?![012]\\})");
                }
                assertThat(message.title(lang) + message.body(lang)).contains("PO-17").doesNotContain("40000", "¥");
                if (!finance) assertThat(message.body(lang)).contains("ROLE", "NODE");
            }
        }
    }

    @Test
    void blanketRule() {
        for (String text : List.of("¥40,000.00", "4.000,00 €", "EUR 40000", "40000美元", "dollari 40000",
                "￥４００００", "40000 SGD", "总额 40000", "金额为40000", "合计:40000", "含税40000", "未税 40000",
                "总金额 ¥40000 > 阈值 ¥35000", "人民币四万")) {
            assertThat(AmountTextMask.maskPurchaseAmounts(text)).as(text).contains("按权限不显示")
                    .doesNotContainPattern("\\p{Nd}|四万");
        }
    }
}
