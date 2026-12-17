package com.cretas.aims.service.reports;

import com.cretas.aims.controller.AIController;
import com.cretas.aims.dto.MobileDTO;
import com.cretas.aims.entity.AIAnalysisResult;
import com.cretas.aims.entity.User;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.exception.GlobalExceptionHandler;
import com.cretas.aims.i18n.RequestLocaleContext;
import com.cretas.aims.i18n.FactoryLocaleResolver;
import com.cretas.aims.i18n.RequestLocaleInterceptor;
import com.cretas.aims.repository.AIAnalysisResultRepository;
import com.cretas.aims.repository.FactorySettingsRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.security.BusinessRowScope;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.security.PriceMaskResolver;
import com.cretas.aims.service.AIEnterpriseService;
import com.cretas.aims.service.MobileService;
import com.cretas.aims.service.PermissionService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class OperatingReportEntryProjectionContractTest {
    /** MockMvc does not restore the thread's request attributes when a request throws; never leak them to later classes. */
    @org.junit.jupiter.api.AfterEach
    void clearRequestContext() { RequestContextHolder.resetRequestAttributes(); }

    private record ExportHints(String locale, String failedMessage, String failedHint,
                               String emptyMessage, String emptyHint) { }

    @Test
    void reportListLocalizesZeroOrderPreviewForAnArchivedChineseReport() throws Exception {
        String factoryId = "SYNTH-R";
        var codec = new OperatingReportCodec(new ObjectMapper().findAndRegisterModules());
        var snapshot = new OperatingReportSnapshot(OperatingReportSnapshot.SCHEMA, OperatingReportSnapshot.Status.SUCCESS,
                "daily", "2026-01-01", "2026-01-01", "synthetic", List.of(),
                List.of(new OperatingReportSnapshot.Section("sales", "销售", false, null,
                        List.of(new OperatingReportSnapshot.Metric("sales.orders", "订单数", BigDecimal.ZERO,
                                "单", null, null, "fixture")))), List.of(), null);
        var report = AIAnalysisResult.builder().id(42L).factoryId(factoryId).reportType("daily")
                .outputLocale("zh-CN").analysisText(codec.encode(snapshot)).expiresAt(LocalDateTime.now().plusDays(1)).build();
        var repository = mock(AIAnalysisResultRepository.class);
        when(repository.findByFactoryIdAndExpiresAtAfterOrderByCreatedAtDesc(eq(factoryId), any())).thenReturn(List.of(report));

        var service = new AIEnterpriseService();
        ReflectionTestUtils.setField(service, "analysisResultRepository", repository);
        ReflectionTestUtils.setField(service, "operatingReports", mock(OperatingReportGenerator.class));
        ReflectionTestUtils.setField(service, "operatingCodec", codec);
        ReflectionTestUtils.setField(service, "operatingProjection", new OperatingReportProjection(codec));
        ReflectionTestUtils.setField(service, "businessRowScope", mock(BusinessRowScope.class));
        var reader = mock(OperatingReportReadAccess.class);
        when(reader.canView(eq(factoryId), any())).thenReturn(true);
        var controller = new AIController();
        ReflectionTestUtils.setField(controller, "aiEnterpriseService", service);
        ReflectionTestUtils.setField(controller, "operatingReadAccess", reader);
        var resolver = new FactoryLocaleResolver(mock(UserRepository.class), mock(FactorySettingsRepository.class));
        var mvc = MockMvcBuilders.standaloneSetup(controller).addInterceptors(new RequestLocaleInterceptor(resolver)).build();

        var expected = Map.of(
                "it-IT", "In questo periodo non ci sono ordini di vendita. Per analizzare le vendite, scegli un periodo con ordini.",
                "zh-CN", "该期间没有销售订单，各项销售数据为 0，建议换一个有订单的期间。");
        for (var fixture : expected.entrySet()) {
            mvc.perform(get("/api/mobile/{factoryId}/ai/reports", factoryId).header("Accept-Language", fixture.getKey()))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.reports[0].financialSummaryText").value(fixture.getValue()));
        }
    }

    @Test
    void bothExportConflictsReturnTheExactHintInTheSavedReportLanguage() throws Exception {
        var service = mock(AIEnterpriseService.class);
        var controller = new AIController();
        ReflectionTestUtils.setField(controller, "aiEnterpriseService", service);
        ReflectionTestUtils.setField(controller, "operatingReadAccess", mock(OperatingReportReadAccess.class));
        var mvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler()).build();

        var fixtures = List.of(
                new ExportHints("zh-CN", "生成失败的报告不能导出",
                        "请回到报告列表重新生成报告，生成成功后再导出",
                        "报告没有可导出的内容",
                        "请重新生成报告后再导出；仍为空请联系管理员检查取数"),
                new ExportHints("en-US", "A failed report cannot be exported.",
                        "Return to the report list and generate the report again. Export it once generation succeeds.",
                        "The report has no exportable content.",
                        "Generate the report again before exporting. If it is still empty, ask an administrator to check the data source."),
                new ExportHints("it-IT", "Un report la cui generazione è fallita non può essere esportato.",
                        "Torna all’elenco dei report e genera di nuovo il report. Esportalo dopo che la generazione è riuscita.",
                        "Il report non contiene contenuti esportabili.",
                        "Genera di nuovo il report prima di esportarlo. Se è ancora vuoto, chiedi a un amministratore di verificare la fonte dei dati.")
        );
        for (var fixture : fixtures) {
            String uiLocale = "zh-CN".equals(fixture.locale()) ? "it-IT" : "zh-CN";
            when(service.getReportDetail("SYNTH-A", 42L, false)).thenReturn(
                    MobileDTO.AICostAnalysisResponse.builder().success(false).outputLocale(fixture.locale()).build());
            when(service.getReportDetail("SYNTH-A", 43L, false)).thenReturn(
                    MobileDTO.AICostAnalysisResponse.builder().success(true).analysis(" ").outputLocale(fixture.locale()).build());
            try (var ignored = RequestLocaleContext.bind(uiLocale)) {
                mvc.perform(get("/api/mobile/SYNTH-A/ai/reports/42/export").param("format", "pdf"))
                        .andExpect(status().isConflict())
                        .andExpect(jsonPath("$.message").value(fixture.failedMessage()))
                        .andExpect(jsonPath("$.actionHint").value(fixture.failedHint()));
                mvc.perform(get("/api/mobile/SYNTH-A/ai/reports/43/export").param("format", "pdf"))
                        .andExpect(status().isConflict())
                        .andExpect(jsonPath("$.message").value(fixture.emptyMessage()))
                        .andExpect(jsonPath("$.actionHint").value(fixture.emptyHint()));
            }
        }
    }

    private static OperatingReportSnapshot.Metric amount(String id, String label, int value) {
        return new OperatingReportSnapshot.Metric(id, label, BigDecimal.valueOf(value),
                id.endsWith(".rate") ? "%" : "元", null, null, "synthetic.sql");
    }

    @Test
    void dailyDetailAndPdfProjectTheSameStoredAmountsForEachReader() throws Exception {
        var mapper = new ObjectMapper().findAndRegisterModules();
        var codec = spy(new OperatingReportCodec(mapper));
        var snapshot = new OperatingReportSnapshot(OperatingReportSnapshot.SCHEMA, OperatingReportSnapshot.Status.SUCCESS,
                "daily", "2026-01-01", "2026-01-01", "synthetic", List.of(), List.of(
                new OperatingReportSnapshot.Section("sales", "销售", true, null, List.of(amount("sales.taxed", "含税销售额", 91375))),
                new OperatingReportSnapshot.Section("margin", "毛利", true, null, List.of(
                        amount("margin.revenue", "收入", 90000), amount("margin.costedRevenue", "已回填成本的收入", 89000),
                        amount("margin.cost", "成本", 62000), amount("margin.profit", "毛利", 27000), amount("margin.rate", "毛利率", 30))),
                new OperatingReportSnapshot.Section("income", "利润表", true, null, List.of(amount("income.totalExpense", "期间费用", 4200))),
                new OperatingReportSnapshot.Section("labor", "人工", true, null, List.of(amount("labor.amount", "人工金额", 7210)))),
                List.of(), null);
        var repository = mock(AIAnalysisResultRepository.class);
        var report = AIAnalysisResult.builder().id(42L).factoryId("SYNTH-A")
                .reportType("daily").isAutoGenerated(true).outputLocale("zh-CN").analysisText(codec.encode(snapshot))
                .expiresAt(LocalDateTime.now().plusDays(1)).build();
        when(repository.findById(42L)).thenReturn(Optional.of(report));
        var permissions = mock(PermissionService.class);
        var users = mock(UserRepository.class);
        var mobile = mock(MobileService.class);
        var rows = mock(BusinessRowScope.class);
        when(rows.creatorIdsForExecution(eq("SYNTH-A"), anyLong(), anyString())).thenReturn(null);
        when(permissions.hasConfiguredPermission(any(User.class), eq("finance:read"), anySet())).thenReturn(true);
        var service = new AIEnterpriseService();
        ReflectionTestUtils.setField(service, "analysisResultRepository", repository);
        ReflectionTestUtils.setField(service, "operatingReports", mock(OperatingReportGenerator.class));
        ReflectionTestUtils.setField(service, "operatingProjection", new OperatingReportProjection(codec));
        ReflectionTestUtils.setField(service, "costVisibility", new PriceMaskResolver(mobile, users, permissions));
        var controller = new AIController();
        ReflectionTestUtils.setField(controller, "aiEnterpriseService", service);
        ReflectionTestUtils.setField(controller, "operatingReportExporter", new OperatingReportExporter());
        ReflectionTestUtils.setField(controller, "operatingReadAccess", new OperatingReportReadAccess(mobile,
                new com.cretas.aims.security.PriceVisibility(permissions), users, rows));
        var mvc = MockMvcBuilders.standaloneSetup(controller).build();
        for (String role : List.of("production_manager", "finance_manager")) {
            boolean finance = role.equals("finance_manager");
            long id = finance ? 322L : 321L;
            var user = new User();
            user.setId(id);
            user.setFactoryId("SYNTH-A");
            user.setRoleCode(role);
            user.setIsActive(true);
            var dto = new com.cretas.aims.dto.user.UserDTO();
            dto.setId(id);
            dto.setFactoryId("SYNTH-A");
            when(mobile.getUserFromToken(role)).thenReturn(dto);
            when(users.findById(id)).thenReturn(Optional.of(user));
            when(users.findByIdAndFactoryId(id, "SYNTH-A")).thenReturn(Optional.of(user));
            when(permissions.hasPermission(user, "finance:read_write")).thenReturn(finance);
            var actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, id, "SYNTH-A", role);
            for (String suffix : List.of("", "/export")) {
                clearInvocations(codec);
                var response = mvc.perform(get("/api/mobile/SYNTH-A/ai/reports/42" + suffix)
                        .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor).header("Authorization", "Bearer " + role))
                        .andExpect(status().isOk()).andReturn().getResponse();
                var rendered = org.mockito.ArgumentCaptor.forClass(OperatingReportSnapshot.class);
                verify(codec).render(rendered.capture(), eq(true));
                for (var section : rendered.getValue().sections()) {
                    for (var metric : section.metrics()) {
                        if (!finance && !Set.of("sales.taxed", "margin.revenue").contains(metric.id())) {
                            assertNull(metric.value(), metric.id());
                            assertEquals(OperatingReportCodec.COST_HIDDEN, metric.missingReason());
                        } else assertNotNull(metric.value(), metric.id());
                    }
                }
                String text;
                if (suffix.isEmpty()) {
                    text = mapper.readTree(response.getContentAsByteArray()).at("/data/reportAnalysis").asText();
                } else try (var pdf = org.apache.pdfbox.pdmodel.PDDocument.load(response.getContentAsByteArray())) {
                    text = new org.apache.pdfbox.text.PDFTextStripper().getText(pdf).replaceAll("\\s+", "");
                }
                assertTrue(text.contains("91375元") && text.contains("90000元"), text);
                assertEquals(!finance, text.contains(OperatingReportCodec.COST_HIDDEN), text);
                for (String figure : List.of("89000元", "62000元", "27000元", "30%", "4200元", "7210元"))
                    assertEquals(finance, text.contains(figure), figure + " " + text);
            }
        }
    }

    @Test void realListDetailAndCacheEntriesFinanceWarehouseFinancePreserveOnlyAllowedBody()throws Exception{
        var mapper=new ObjectMapper().findAndRegisterModules();var codec=new OperatingReportCodec(mapper);var projection=new OperatingReportProjection(codec);
        var permissions=mock(PermissionService.class);var mobile=mock(MobileService.class);var users=mock(com.cretas.aims.repository.UserRepository.class);
        var rowScope=mock(BusinessRowScope.class);
        when(rowScope.creatorIdsForExecution(eq("SYNTH-A"),eq(321L),anyString())).thenReturn(null);
        // Production injects the same BusinessRowScope into AIEnterpriseService (required @Autowired); the
        // report list/detail entries read the request's row policy through it. Both views come from one policy.
        when(rowScope.creatorIds("SYNTH-A")).thenReturn(null);
        var reader=new OperatingReportReadAccess(mobile,new com.cretas.aims.security.PriceVisibility(permissions),users,rowScope);
        var repository=mock(AIAnalysisResultRepository.class);var service=new AIEnterpriseService();var controller=new AIController();
        ReflectionTestUtils.setField(service, "costVisibility", new PriceMaskResolver(mobile, users, permissions));
        var exporter = mock(OperatingReportExporter.class);
        when(exporter.pdf(anyString(), anyString(), anyString())).thenAnswer(call ->
                call.<String>getArgument(0).getBytes(StandardCharsets.UTF_8));
        ReflectionTestUtils.setField(controller, "operatingReportExporter", exporter);
        var generator=mock(OperatingReportGenerator.class);when(generator.isFactory("SYNTH-A")).thenReturn(true);
        ReflectionTestUtils.setField(service,"operatingReports",generator);
        ReflectionTestUtils.setField(service,"analysisResultRepository",repository);ReflectionTestUtils.setField(service,"operatingProjection",projection);
        ReflectionTestUtils.setField(service,"operatingCodec",codec);ReflectionTestUtils.setField(service,"operatingReadAccess",reader);
        ReflectionTestUtils.setField(service,"businessRowScope",rowScope);
        ReflectionTestUtils.setField(controller,"aiEnterpriseService",service);ReflectionTestUtils.setField(controller,"mobileService",mobile);ReflectionTestUtils.setField(controller,"operatingReadAccess",reader);
        var snapshot=new OperatingReportSnapshot(OperatingReportSnapshot.SCHEMA,OperatingReportSnapshot.Status.SUCCESS,"daily","2026-01-01","2026-01-01","synthetic",List.of(),
                List.of(new OperatingReportSnapshot.Section("profit","成本毛利",true,"synthetic query",List.of(new OperatingReportSnapshot.Metric("synthetic.profit","毛利",new BigDecimal("55321"),"元",null,BigDecimal.ONE,"synthetic.sql"))),
                        new OperatingReportSnapshot.Section("sales","销售",true,"销售订单",List.of(
                                amount("sales.taxed","含税销售额",91375), amount("sales.tax","税额",1234))),
                        new OperatingReportSnapshot.Section("margin","毛利汇总",true,"成本覆盖",List.of(
                                new OperatingReportSnapshot.Metric("margin.revenue","产品折后未税收入",
                                        BigDecimal.valueOf(90000),"元",null,new BigDecimal("0.67"),"synthetic.sql"),
                                amount("margin.costedRevenue","已回填成本的收入",89000),
                                amount("margin.cost","已回填成本",62000).withPrevious(BigDecimal.valueOf(53100)),
                                amount("margin.profit","毛利",27000), amount("margin.rate","毛利率",30))),
                        new OperatingReportSnapshot.Section("profitHigh","毛利高榜",true,"榜单",List.of(
                                amount("profitHigh.P1.profit","榜首产品 毛利",15300))),
                        new OperatingReportSnapshot.Section("income","利润表",true,"月度",List.of(
                                amount("income.totalRevenue","营业收入",94100), amount("income.totalCost","营业成本",71000),
                                amount("income.totalExpense","期间费用",4200), amount("income.incomeTax","所得税",980),
                                amount("income.netProfit","净利润",18900))),
                        new OperatingReportSnapshot.Section("labor","人工",true,"人工",List.of(
                                amount("labor.amount","人工金额",7210)))),
                List.of(new OperatingReportSnapshot.Insight(OperatingReportSnapshot.InsightKind.REVIEW_RECORDED_VALUE,"synthetic.profit",OperatingReportSnapshot.Action.REVIEW_PROFIT)),null);
        var projected = OperatingReportProjection.withoutCosts(snapshot);
        var metrics = projected.sections().stream().flatMap(section -> section.metrics().stream())
                .collect(java.util.stream.Collectors.toMap(OperatingReportSnapshot.Metric::id, metric -> metric));
        assertNull(metrics.get("margin.revenue").coverage());
        for (String id : List.of("margin.costedRevenue", "margin.cost", "margin.profit", "margin.rate",
                "income.totalCost", "income.totalExpense", "income.netProfit", "labor.amount")) {
            var hidden = metrics.get(id);
            assertNull(hidden.value(), id);
            assertNull(hidden.previousValue(), id);
            assertNull(hidden.coverage(), id);
            assertNull(hidden.detail(), id);
            assertEquals(OperatingReportCodec.COST_HIDDEN, hidden.missingReason(), id);
        }
        var record=AIAnalysisResult.builder().id(42L).factoryId("SYNTH-A").reportType("daily").analysisText(codec.encode(snapshot)).expiresAt(LocalDateTime.now().plusDays(30)).build();record.setCreatedAt(LocalDateTime.now());
        when(repository.findById(42L)).thenReturn(Optional.of(record));when(repository.findByFactoryIdAndExpiresAtAfterOrderByCreatedAtDesc(eq("SYNTH-A"),any())).thenReturn(List.of(record));
        var actor=new AtomicReference<User>();when(mobile.getUserFromToken(anyString())).thenAnswer(call->{
            var dto=new com.cretas.aims.dto.user.UserDTO();dto.setId(actor.get().getId());dto.setFactoryId(actor.get().getFactoryId());return dto;
        });
        when(users.findById(321L)).thenAnswer(call->Optional.of(actor.get()));
        when(users.findByIdAndFactoryId(321L,"SYNTH-A")).thenAnswer(call->Optional.of(actor.get()));
        var grant=new java.util.concurrent.atomic.AtomicBoolean();
        when(permissions.hasConfiguredPermission(any(User.class),eq("finance:read"),anySet()))
                .thenAnswer(call -> !"viewer".equals(call.<User>getArgument(0).getRoleCode()));
        when(permissions.hasPermission(any(User.class),eq("finance:read_write"))).thenAnswer(call->grant.get());
        when(permissions.hasAnyPermission(any(User.class), eq("analytics:read_write"))).thenReturn(true);
        var usage = mock(com.cretas.aims.repository.AIQuotaUsageRepository.class);
        when(usage.findByFactoryIdAndWeekStart(eq("SYNTH-A"), any())).thenReturn(Optional.of(
                com.cretas.aims.entity.AIQuotaUsage.builder().usedCount(0).quotaLimit(100).build()));
        var quotas = mock(com.cretas.aims.repository.config.AIQuotaConfigRepository.class);
        when(quotas.findByFactoryIdAndQuestionType("SYNTH-A", "time_range")).thenReturn(
                List.of(com.cretas.aims.entity.config.AIQuotaConfig.builder().quotaCost(1).build()));
        ReflectionTestUtils.setField(service, "quotaUsageRepository", usage);
        ReflectionTestUtils.setField(service, "quotaConfigRepository", quotas);
        when(generator.manual(eq("SYNTH-A"), any(), eq("daily"), any(), any())).thenReturn(record);
        MockMvc mvc=MockMvcBuilders.standaloneSetup(controller).addInterceptors(
                new com.cretas.aims.config.PermissionInterceptor(permissions, users, mapper)).build();
        for(String role:List.of("finance_manager","dispatcher","production_manager","viewer","sales_manager",
                "procurement_manager","department_admin","finance_manager")){
            boolean allowed = role.equals("finance_manager");
            boolean prices = !role.equals("viewer");
            grant.set(allowed);
            User user=new User();user.setId(321L);user.setIsActive(true);user.setFactoryId("SYNTH-A");user.setRoleCode(role);actor.set(user);
            var identity = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER,321L,"SYNTH-A",role);
            if (role.equals("production_manager")) {
                mvc.perform(post("/api/mobile/SYNTH-A/ai/reports/generate")
                        .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, identity).requestAttr("userId", 321L)
                        .header("Authorization","Bearer SYNTHETIC_TOKEN").contentType("application/json")
                        .content("{\"reportType\":\"daily\"}"))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.data.reportAnalysis", org.hamcrest.Matchers.containsString("91375元")))
                        .andExpect(jsonPath("$.data.reportAnalysis", org.hamcrest.Matchers.containsString(OperatingReportCodec.COST_HIDDEN)))
                        .andExpect(jsonPath("$.data.reportAnalysis", org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("62000元"))));
            }
            String detail=mvc.perform(get("/api/mobile/SYNTH-A/ai/reports/42").requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, identity).header("Authorization","Bearer SYNTHETIC_TOKEN")).andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
            String list=mvc.perform(get("/api/mobile/SYNTH-A/ai/reports").requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, identity).header("Authorization","Bearer SYNTHETIC_TOKEN")).andReturn().getResponse().getContentAsString();
            String exported=new String(mvc.perform(get("/api/mobile/SYNTH-A/ai/reports/42/export").requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, identity)
                    .header("Authorization","Bearer SYNTHETIC_TOKEN")).andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray(), StandardCharsets.UTF_8);
            for (String text : List.of(detail, exported)) {
                for (String value : List.of("91375元", "1234元", "90000元", "94100元", "980元"))
                    assertEquals(prices, text.contains(value), role + " sales " + value);
                for (String value : List.of("89000元", "62000元", "27000元", "30%", "榜首产品", "7210元", "71000元", "4200元", "18900元"))
                    assertEquals(allowed, text.contains(value), role + " cost " + value);
                assertEquals(prices && !allowed, text.contains(OperatingReportCodec.COST_HIDDEN));
            }
            assertEquals(allowed,detail.contains("55321"),"financial detail");
            assertEquals(allowed,list.contains("55321"),"financial list summary");
            assertFalse(detail.contains("synthetic.sql"));assertFalse(detail.contains("principalType"));
            assertEquals(allowed,detail.contains("复核已过账凭证"),"financial conclusion");
            MockHttpServletRequest request=new MockHttpServletRequest();request.addHeader("Authorization","Bearer SYNTHETIC_TOKEN");RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
            request.setAttribute(AuthenticatedActor.REQUEST_ATTRIBUTE, identity);
            try {
                var cache=(com.cretas.aims.dto.MobileDTO.AICostAnalysisResponse)ReflectionTestUtils.invokeMethod(service,"buildResponseFromCache",record,"SYNTH-A");
                assertEquals(prices,cache.getReportAnalysis()!=null);assertFalse(cache.getAnalysis().contains("55321"));
                if (prices) {
                    assertTrue(cache.getReportAnalysis().contains("90000元"));
                    assertEquals(allowed, cache.getReportAnalysis().contains("55321"));
                }
            } finally {RequestContextHolder.resetRequestAttributes();}
        }
        // The same user still has price permission, but now has an explicit row restriction.
        actor.get().setRoleCode("production_manager");
        when(rowScope.creatorIdsForExecution("SYNTH-A",321L,"production_manager")).thenReturn(List.of(321L));
        when(rowScope.creatorIds("SYNTH-A")).thenReturn(List.of(321L));
        String detail=mvc.perform(get("/api/mobile/SYNTH-A/ai/reports/42").header("Authorization","Bearer SYNTHETIC_TOKEN"))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        String list=mvc.perform(get("/api/mobile/SYNTH-A/ai/reports").header("Authorization","Bearer SYNTHETIC_TOKEN"))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        for(String body:List.of(detail,list)){
            assertFalse(body.contains("55321"));
            assertFalse(body.contains("91375"));
            assertFalse(body.contains("复核已过账凭证"));
        }
        MockHttpServletRequest restrictedRequest=new MockHttpServletRequest();
        restrictedRequest.addHeader("Authorization","Bearer SYNTHETIC_TOKEN");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(restrictedRequest));
        try {
            var cache=(com.cretas.aims.dto.MobileDTO.AICostAnalysisResponse)ReflectionTestUtils.invokeMethod(service,"buildResponseFromCache",record,"SYNTH-A");
            assertNull(cache.getReportAnalysis());
            assertFalse(cache.getAnalysis().contains("55321"));
            assertFalse(cache.getAnalysis().contains("复核已过账凭证"));
            var generation=new com.cretas.aims.dto.AIRequestDTO.ReportGenerationRequest();
            generation.setReportType("daily");
            var denied=assertThrows(BusinessException.class,()->controller.generateReport("SYNTH-A",generation,restrictedRequest));
            assertTrue(denied.getMessage().contains("全工厂数据范围"));
            // Only the earlier whole-factory production manager reached the generator.
            verify(generator,times(1)).manual(any(),any(),any(),any(),any());
        } finally {RequestContextHolder.resetRequestAttributes();}
        User foreign=new User();foreign.setId(321L);foreign.setRoleCode("finance_manager");foreign.setFactoryId("SYNTH-B");actor.set(foreign);
        assertFalse(mvc.perform(get("/api/mobile/SYNTH-A/ai/reports/42").header("Authorization","Bearer SYNTHETIC_TOKEN")).andReturn().getResponse().getContentAsString().contains("55321"));
        assertFalse(reader.current("SYNTH-A"));
    }
    @Test void knownRestaurantRetainsLegacyListDetailCacheAndManualReportContracts()throws Exception{
        var mapper=new ObjectMapper().findAndRegisterModules();var codec=new OperatingReportCodec(mapper);
        var factories=mock(com.cretas.aims.repository.FactoryRepository.class);
        var restaurant=new com.cretas.aims.entity.Factory();restaurant.setId("SYNTH-R");restaurant.setType(com.cretas.aims.entity.enums.FactoryType.RESTAURANT);
        when(factories.findById("SYNTH-R")).thenReturn(Optional.of(restaurant));
        var generator=new OperatingReportGenerator(factories,mock(PermissionService.class),mock(OperatingReportCollector.class),new OperatingReportAssembler(),codec,mock(OperatingReportStore.class),mock(com.cretas.aims.ai.client.PythonLLMClient.class),mock(com.cretas.aims.repository.config.AIReportPromptConfigRepository.class));
        var service=spy(new AIEnterpriseService());var repository=mock(AIAnalysisResultRepository.class);var reader=mock(OperatingReportReadAccess.class);
        ReflectionTestUtils.setField(service,"analysisResultRepository",repository);ReflectionTestUtils.setField(service,"operatingReports",generator);
        ReflectionTestUtils.setField(service,"operatingCodec",codec);ReflectionTestUtils.setField(service,"operatingProjection",new OperatingReportProjection(codec));
        ReflectionTestUtils.setField(service,"operatingReadAccess",reader);
        var rowScope=mock(BusinessRowScope.class);
        when(rowScope.creatorIds("SYNTH-R")).thenReturn(null);
        ReflectionTestUtils.setField(service,"businessRowScope",rowScope);
        doReturn(com.cretas.aims.dto.MobileDTO.AIQuotaInfo.builder().total(100).used(0).remaining(100).build()).when(service).getQuotaInfo("SYNTH-R");
        String legacy="# Existing restaurant cost report 55321\n"+"query text ".repeat(30);
        var record=AIAnalysisResult.builder().id(43L).factoryId("SYNTH-R").reportType("weekly").analysisText(legacy).periodStart(LocalDateTime.of(2026,1,1,0,0)).periodEnd(LocalDateTime.of(2026,1,7,23,59,59)).expiresAt(LocalDateTime.now().plusDays(30)).build();record.setCreatedAt(LocalDateTime.now());
        when(repository.findById(43L)).thenReturn(Optional.of(record));when(repository.findByFactoryIdAndExpiresAtAfterOrderByCreatedAtDesc(eq("SYNTH-R"),any())).thenReturn(List.of(record));
        var request=com.cretas.aims.dto.MobileDTO.AIReportListRequest.builder().startDate(LocalDateTime.of(2026,2,1,0,0)).build();
        var costs=mock(PriceMaskResolver.class);
        ReflectionTestUtils.setField(service,"costVisibility",costs);
        when(reader.canView(eq("SYNTH-R"),any())).thenReturn(true);
        var list=service.getReportList("SYNTH-R",request,true);assertEquals(1,list.getTotal());
        assertEquals(legacy.substring(0,200)+"...",list.getReports().get(0).getSummaryText());assertNull(list.getReports().get(0).getFinancialSummaryText());
        var detail=service.getReportDetail("SYNTH-R",43L,true);assertEquals(legacy,detail.getAnalysis());assertNull(detail.getReportAnalysis());assertTrue(detail.getCacheHit());assertNotNull(detail.getQuota());
        var cache=(com.cretas.aims.dto.MobileDTO.AICostAnalysisResponse)ReflectionTestUtils.invokeMethod(service,"buildResponseFromCache",record,"SYNTH-R");assertEquals(legacy,cache.getAnalysis());
        var mobile=mock(MobileService.class);var actor=new com.cretas.aims.dto.user.UserDTO();actor.setId(321L);actor.setFactoryId("SYNTH-R");when(mobile.getUserFromToken("SYNTHETIC_TOKEN")).thenReturn(actor);
        var controller=new AIController();ReflectionTestUtils.setField(controller,"aiEnterpriseService",service);ReflectionTestUtils.setField(controller,"operatingReadAccess",reader);ReflectionTestUtils.setField(controller,"mobileService",mobile);
        MockMvc mvc=MockMvcBuilders.standaloneSetup(controller).build();
        var body=mapper.readTree(mvc.perform(get("/api/mobile/SYNTH-R/ai/reports/43")).andReturn().getResponse().getContentAsString());assertEquals(legacy,body.path("data").path("analysis").asText());
        var listBody=mapper.readTree(mvc.perform(get("/api/mobile/SYNTH-R/ai/reports")).andReturn().getResponse().getContentAsString());assertEquals(legacy.substring(0,200)+"...",listBody.path("data").path("reports").get(0).path("summaryText").asText());
        var generation=new com.cretas.aims.dto.AIRequestDTO.ReportGenerationRequest();generation.setReportType("weekly");generation.setStartDate(java.time.LocalDate.of(2026,1,1));generation.setEndDate(java.time.LocalDate.of(2026,1,7));
        doReturn(detail).when(service).analyzeTimeRangeCost(eq("SYNTH-R"),eq(321L),any(),any(),eq("weekly"),isNull(),any());
        var http=new MockHttpServletRequest();http.addHeader("Authorization","Bearer SYNTHETIC_TOKEN");assertEquals(legacy,controller.generateReport("SYNTH-R",generation,http).getData().getAnalysis());
        verify(service).analyzeTimeRangeCost(eq("SYNTH-R"),eq(321L),any(),any(),eq("weekly"),isNull(),eq(http));
        verify(reader,times(2)).canView(eq("SYNTH-R"),any());
        verifyNoMoreInteractions(reader);
        when(costs.shouldMaskOperationalCost()).thenReturn(true);
        when(costs.shouldMaskOperationalCost(any())).thenReturn(true);
        record.setIsAutoGenerated(false);
        for (String period : List.of("daily", "weekly", "monthly")) {
            record.setReportType(period);
            for (String endpoint : List.of("/43", "")) {
                String masked = mvc.perform(get("/api/mobile/SYNTH-R/ai/reports" + endpoint))
                        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
                assertFalse(masked.contains("55321"));
            }
            var hidden = (MobileDTO.AICostAnalysisResponse) ReflectionTestUtils.invokeMethod(
                    service, "buildResponseFromCache", record, "SYNTH-R");
            assertFalse(hidden.getAnalysis().contains("55321"));
            assertNull(hidden.getReportAnalysis());
        }
        assertThrows(BusinessException.class, () -> controller.generateReport("SYNTH-R", generation, http));
        when(reader.canView(eq("SYNTH-R"),any())).thenReturn(false);
        // Negative control through the real controller: a row-restricted caller no longer gets the legacy
        // whole-factory cost report (SEC-SURFACE), while the same request with full scope above did.
        when(rowScope.creatorIds("SYNTH-R")).thenReturn(List.of(321L));
        try {
            var scopedOut=assertThrows(jakarta.servlet.ServletException.class,()->mvc.perform(get("/api/mobile/SYNTH-R/ai/reports/43")));
            assertTrue(scopedOut.getCause() instanceof BusinessException scoped && scoped.getMessage().contains("全工厂数据范围"));
        } finally {RequestContextHolder.resetRequestAttributes();}
        var scopedList=mapper.readTree(mvc.perform(get("/api/mobile/SYNTH-R/ai/reports")).andReturn().getResponse().getContentAsString());
        assertEquals(0,scopedList.path("data").path("reports").size());
        assertFalse(scopedList.toString().contains("55321"));
        when(rowScope.creatorIds("SYNTH-R")).thenReturn(null);
        record.setReportType("time_range");
        assertFalse(service.getReportList("SYNTH-R",request,false).getReports().get(0).getSummaryText().contains("55321"));
        assertFalse(service.getReportDetail("SYNTH-R",43L,false).getAnalysis().contains("55321"));
        var costCache=(com.cretas.aims.dto.MobileDTO.AICostAnalysisResponse)ReflectionTestUtils.invokeMethod(service,"buildResponseFromCache",record,"SYNTH-R");
        assertFalse(costCache.getAnalysis().contains("55321"));
        when(costs.shouldMaskOperationalCost()).thenReturn(false);
        var financeCache=(com.cretas.aims.dto.MobileDTO.AICostAnalysisResponse)ReflectionTestUtils.invokeMethod(service,"buildResponseFromCache",record,"SYNTH-R");
        assertEquals(legacy,financeCache.getAnalysis());
        record.setReportType("weekly");
        record.setIsAutoGenerated(true);
        assertFalse(service.getReportList("SYNTH-R",request,false).getReports().get(0).getSummaryText().contains("55321"));
        assertFalse(service.getReportDetail("SYNTH-R",43L,false).getAnalysis().contains("55321"));
        assertEquals(legacy,service.getReportDetail("SYNTH-R",43L,true).getAnalysis());
        var restrictedCache=(com.cretas.aims.dto.MobileDTO.AICostAnalysisResponse)ReflectionTestUtils.invokeMethod(service,"buildResponseFromCache",record,"SYNTH-R");
        assertFalse(restrictedCache.getAnalysis().contains("55321"));

        // A legacy tenant can still have a structured report in its history. Its financial projection applies.
        var snapshot = new OperatingReportSnapshot(
                OperatingReportSnapshot.SCHEMA, OperatingReportSnapshot.Status.SUCCESS, "weekly",
                "2026-01-01", "2026-01-07", "synthetic", List.of(),
                List.of(new OperatingReportSnapshot.Section("income", "利润表", true, "synthetic",
                        List.of(new OperatingReportSnapshot.Metric("income.netProfit", "净利润",
                                new BigDecimal("66849"), "元", null, BigDecimal.ONE, "synthetic.sql")))),
                List.of(), null);
        record.setIsAutoGenerated(false);
        record.setAnalysisText(codec.encode(snapshot));

        String projectedDetail = mvc.perform(get("/api/mobile/SYNTH-R/ai/reports/43"))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        String projectedList = mvc.perform(get("/api/mobile/SYNTH-R/ai/reports"))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        var projectedCache = (com.cretas.aims.dto.MobileDTO.AICostAnalysisResponse)
                ReflectionTestUtils.invokeMethod(service, "buildResponseFromCache", record, "SYNTH-R");
        var authorizedDetail = service.getReportDetail("SYNTH-R", 43L, true);
        var authorizedList = service.getReportList("SYNTH-R", request, true).getReports().get(0);
        when(reader.current("SYNTH-R")).thenReturn(true);
        var authorizedCache = (com.cretas.aims.dto.MobileDTO.AICostAnalysisResponse)
                ReflectionTestUtils.invokeMethod(service, "buildResponseFromCache", record, "SYNTH-R");
        assertAll(
                () -> assertFalse(projectedDetail.contains("66849"), "structured detail must withhold financial figures"),
                () -> assertFalse(projectedDetail.contains(OperatingReportSnapshot.SCHEMA)),
                () -> assertTrue(projectedDetail.contains("经营分析报告"), "structured detail still exposes public content"),
                () -> assertFalse(projectedList.contains("66849"), "structured summary must withhold financial figures"),
                () -> assertTrue(projectedList.contains("经营分析报告"), "structured list still exposes a public summary"),
                () -> assertFalse(projectedCache.getAnalysis().contains("66849"), "structured cache must withhold financial figures"),
                () -> assertNull(projectedCache.getReportAnalysis()),
                () -> assertTrue(authorizedList.getFinancialSummaryText().contains("66849")),
                () -> {
                    for (var response : List.of(authorizedDetail, authorizedCache)) {
                        assertNotNull(response.getReportAnalysis());
                        assertTrue(response.getReportAnalysis().contains("66849"),
                                "ALL can still see the rendered financial body");
                        assertFalse(response.getReportAnalysis().contains(OperatingReportSnapshot.SCHEMA));
                        assertFalse(response.getReportAnalysis().contains("synthetic.sql"));
                    }
                });

        record.setAnalysisText("{\"schema\":\"CRETAS_OPERATING_REPORT_V1\",\"netProfit\":66849");
        var invalid = service.getReportDetail("SYNTH-R", 43L, false);
        assertFalse(invalid.getSuccess());
        assertFalse(invalid.getAnalysis().contains("66849"));
        record.setAnalysisText(legacy);
        record.setIsAutoGenerated(true);
        when(factories.findById("SYNTH-R")).thenReturn(Optional.empty());
        assertFalse(generator.usesLegacyReportContract("SYNTH-R"),"Unknown tenant must not gain the legacy raw-body bypass");
        assertFalse(service.getReportDetail("SYNTH-R",43L,false).getAnalysis().contains("55321"));
    }
}
