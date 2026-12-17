package com.cretas.aims.security;

import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.*;
import com.cretas.aims.dto.common.PageResponse;
import com.cretas.aims.entity.User;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.service.impl.PermissionServiceImpl;
import com.cretas.aims.mcp.*;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.mockito.Mockito;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import java.lang.reflect.*;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import static org.mockito.Mockito.*;
import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.Arguments;
import java.util.stream.Stream;

class ReviewedToolListShapeContractTest {
    /** 同一 JVM 里别的测试可能留下「隐藏价格」的线程状态（线上由 PriceSensitiveContextFilter 清）。 */
    @org.junit.jupiter.api.BeforeEach
    @org.junit.jupiter.api.AfterEach
    void isolatePriceContext() {
        com.cretas.aims.security.PriceSensitiveContext.clear();
    }

    static final String PREFIX = "com.cretas.aims.";
    static final String FACTORY = "REVIEW2180";
    static final String MATERIAL = "MB-2180";
    static final ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule())
            .registerModule(new com.cretas.aims.config.PriceSensitiveJacksonConfig().priceSensitiveJacksonModule());
    static final BigDecimal AMOUNT = new BigDecimal("71823.45");
    static final LocalDate DATE = LocalDate.of(2026, 1, 12);
    static final PriceFieldResponseAdvice advice = new PriceFieldResponseAdvice();
    static final PermissionServiceImpl perms = new PermissionServiceImpl();
    static final UserRepository users = mock(UserRepository.class);
    // SEC-COUNTERPARTY-FIELDS: CRM tools project balances through the real Spring bean. Built in configure()
    // from the real PriceVisibility over `perms` and a real DataScopeResolver, so ADMIN (factory-wide) vs
    // VIEWER (denied) is decided by the production permission path, not stubbed here.
    static ArApAmountAccess arApAccess;

    record Actor(String label, Long id, String role, AuthenticatedActorType type) {}
    static final Actor ADMIN = new Actor("factory", 1L, "factory_super_admin", AuthenticatedActorType.FACTORY_USER);
    static final Actor FINANCE = new Actor("finance", 2L, "finance_manager", AuthenticatedActorType.FACTORY_USER);
    static final Actor WAREHOUSE = new Actor("warehouse", 3L, "warehouse_manager", AuthenticatedActorType.FACTORY_USER);
    static final Actor VIEWER = new Actor("viewer", 4L, "viewer", AuthenticatedActorType.FACTORY_USER);
    static final Actor CONFIGURED = new Actor("configured", 5L, "viewer", AuthenticatedActorType.FACTORY_USER);
    static final Actor SALES = new Actor("sales", 6L, "sales_manager", AuthenticatedActorType.FACTORY_USER);

    record Case(String path, String label, String args, String variant) {
        Case(String path) { this(path, "", "{}", ""); }
        Case(String path,String args) { this(path, "", args, ""); }
        String className() { return PREFIX + "ai.tool.impl." + path + "Tool"; }
    }
    static final List<Case> CASES = List.of(
        new Case("material.MaterialBatchQuery"), new Case("material.MaterialBatchQuery","page2","{\"page\":2,\"size\":1}",""),
        new Case("material.MaterialBatchQuery","same-name","{\"materialName\":\"合成原料\"}","same-name"),
        new Case("material.MaterialBatchQuery","name-required","{\"originalUserInput\":\"查询合成原料和备选原料档案\"}","name-required"),
        new Case("material.MaterialBatchQuery","empty","{}","empty"),
        new Case("material.MaterialBatchWipQuery"), new Case("material.MaterialExpiredQuery"),
        new Case("material.MaterialBatchUse","{\"batchId\":\"MB-2180\",\"quantity\":2}"),
        new Case("material.MaterialBatchUse","preview","{\"batchId\":\"MB-2180\",\"quantity\":2}","preview"),
        new Case("material.MaterialBatchUse","error","{\"batchId\":\"MB-2180\",\"quantity\":0}","error"),
        new Case("crm.CustomerList"), new Case("crm.CustomerActive"), new Case("crm.CustomerByType","{\"type\":\"RESTAURANT\"}"),
        new Case("crm.CustomerStats"), new Case("crm.SupplierList"), new Case("crm.SupplierActive"),
        new Case("crm.SupplierByCategory","{\"category\":\"PACKAGING\"}"), new Case("crm.SupplierSearch","{\"keyword\":\"合成\"}"),
        new Case("crm.SupplierRanking"), new Case("equipment.EquipmentList"), new Case("equipment.EquipmentDetail","{\"equipmentId\":\"1\"}"),
        new Case("equipment.EquipmentStats"), new Case("equipment.EquipmentStatusQuery"),
        new Case("purchase.PurchaseOrderList"), new Case("purchase.PurchaseOrderDetail","{\"orderId\":\"PO-2180\"}"),
        new Case("purchase.PurchaseStats"), new Case("returnorder.ReturnOrderList"),
        new Case("returnorder.ReturnOrderList","empty","{}","empty"), new Case("returnorder.ReturnOrderDetail","{\"returnOrderId\":\"RO-2180\"}"),
        new Case("returnorder.ReturnStats"), new Case("transfer.TransferList"), new Case("transfer.TransferDetail","{\"transferId\":\"TR-2180\"}"),
        new Case("transfer.TransferStats"), new Case("processing.ProcessingBatchDetail","{\"batchId\":\"1\"}"),
        new Case("processing.ProcessingBatchList"), new Case("processing.ProcessTaskAnalysis"),
        new Case("processing.ProcessTaskSummary","{\"taskId\":\"1\"}"), new Case("production.ProductionProgressDashboard"),
        new Case("finance.VoucherGenerate","{\"businessType\":\"PURCHASE_ORDER\",\"businessId\":\"PO-2180\"}"),
        new Case("finance.FinanceStats","{\"startDate\":\"2026-01-01\",\"endDate\":\"2026-01-31\"}"),
        new Case("report.ReportFinance","{\"period\":\"month\"}"),
        new Case("report.ReportDashboardOverview"),
        new Case("report.ReportDashboardOverview","nested-bom-chart-export","{}","nested-bom-chart-export"),
        new Case("indicator.IndicatorAlert","{\"category\":\"RESTAURANT\",\"min_severity\":\"ALL\"}"),
        new Case("hr.AttendanceStats","{\"startDate\":\"2026-01-01\",\"endDate\":\"2026-01-31\"}"),
        new Case("quality.QualityStatsQuery"), new Case("dictionary.DictionaryList"),
        new Case("alert.AlertList"), new Case("alert.AlertActive"),
        new Case("alert.AlertByLevel", "{\"level\":\"WARNING\"}"),
        new Case("alert.AlertByEquipment", "{\"equipmentId\":\"EQ2180\"}"),
        new Case("quality.QualityRecordQuery"), new Case("quality.QualityCheckQuery"),
        new Case("shipment.ShipmentQuery"),
        new Case("shipment.ShipmentByDate", "{\"startDate\":\"2026-01-01\",\"endDate\":\"2026-01-31\"}"),
        new Case("shipment.ShipmentByCustomer", "{\"customerId\":\"C-2180\"}"),
        new Case("scale.ScaleListDevices")
    );

    static Field field(Class<?> type, String name) throws Exception {
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException ignored) {}
        }
        throw new NoSuchFieldException(type.getName() + "." + name);
    }

    static void inject(Object o, String name, Object value) throws Exception {
        field(o.getClass(), name).set(o, value);
    }

    @BeforeAll
    static void configure() throws Exception {
        for (Actor a : List.of(ADMIN, FINANCE, WAREHOUSE, VIEWER, CONFIGURED, SALES)) {
            var user = new User();
            user.setId(a.id());
            user.setFactoryId(FACTORY);
            user.setRoleCode(a.role());
            user.setIsActive(true);
            when(users.findById(a.id())).thenReturn(Optional.of(user));
            when(users.findByIdAndFactoryId(a.id(), FACTORY)).thenReturn(Optional.of(user));
        }
        var pconfig = mock(com.cretas.aims.repository.permission.PlatformRolePermissionRepository.class);
        when(pconfig.findByRoleCodeAndModuleCodeAndDeletedAtIsNull(anyString(), anyString())).thenAnswer(inv -> {
            String module = inv.getArgument(1);
            if (!Set.of("warehouse","inventory","sales","analytics").contains(module)) return Optional.empty();
            var row = new com.cretas.aims.entity.permission.PlatformRolePermission();
            row.setRoleCode(inv.getArgument(0));
            row.setModuleCode(module);
            row.setPermissionLevel(module.equals("analytics") ? "rw" : "r");
            return Optional.of(row);
        });
        inject(perms,"platformRepo",pconfig);
        inject(perms,"factoryConfigRepo",mock(com.cretas.aims.repository.config.FactoryModuleConfigRepository.class));
        Field employeePermissions = field(PermissionServiceImpl.class, "employeeModulePermissions");
        employeePermissions.set(perms, mock(employeePermissions.getType(), invocation -> {
            if (invocation.getMethod().getName().equals("apply")) {
                User employee = invocation.getArgument(0);
                String module = invocation.getArgument(1);
                if (employee.getId().equals(CONFIGURED.id()) && module.equals("procurement")) return "r";
                return invocation.getArgument(2);
            }
            if (invocation.getMethod().getName().equals("overrides")) {
                User user = invocation.getArgument(0);
                return user.getId().equals(CONFIGURED.id()) ? Map.of("procurement", "r") : Map.of();
            }
            return Mockito.RETURNS_DEFAULTS.answer(invocation);
        }));
        inject(advice, "userRepository", users);
        inject(advice, "permissionService", perms);
        inject(advice, "objectMapper", mapper);
        // Ledger scope: no factory_role_data_scopes rows (strict read -> fail closed for non-admin roles);
        // factory_super_admin resolves to ALL inside DataScopeResolver itself.
        var scopes = new DataScopeResolver(users, mock(com.cretas.aims.repository.RoleDefinitionRepository.class),
                mock(org.springframework.jdbc.core.JdbcTemplate.class));
        arApAccess = new ArApAmountAccess(new PriceVisibility(perms), users, scopes);
    }

    static void values(Object bean, Object... fields) throws Exception {
        for (int i = 0; i < fields.length; i += 2) {
            String name = (String) fields[i];
            Object value = fields[i+1];
            try {
                Field f = field(bean.getClass(), name);
                if (value instanceof String text && f.getType().isEnum()) {
                    value = Enum.valueOf((Class) f.getType(), text);
                } else if (value instanceof Integer n && f.getType() == Long.class) {
                    value = n.longValue();
                } else if (value instanceof Integer n && f.getType() == BigDecimal.class) {
                    value = BigDecimal.valueOf(n);
                }
                f.set(bean,value);
            } catch (NoSuchFieldException ignored) {}
        }
    }

    static Object bean(Class<?> type) throws Exception {
        if (type.isEnum()) return type.getEnumConstants()[0];
        if (type == String.class) return "REVIEW";
        if (type == Long.class || type == long.class) return 1L;
        if (type == Integer.class || type == int.class) return 1;
        if (type == BigDecimal.class) return BigDecimal.valueOf(4);
        Object o = type.getDeclaredConstructor().newInstance();
        switch(type.getSimpleName()) {
            case "MaterialBatchDTO" -> values(o,"id","M-2180","factoryId",FACTORY,"batchNumber",MATERIAL,
                "materialName","合成原料","materialTypeId","T-1","status","AVAILABLE","unit","kg",
                "receiptDate",DATE,"expireDate",DATE.plusDays(30),"receiptQuantity",17,"currentQuantity",11,
                "quantityUnit","kg","totalValue",AMOUNT,"totalPrice",AMOUNT,"unitPrice",new BigDecimal("4224.91"));
            case "CustomerDTO" -> values(o,"id","C-2180","customerCode","C2180","name","合成餐饮客户",
                "customerType","RESTAURANT","type","RESTAURANT","creditLimit",AMOUNT,"currentBalance",AMOUNT);
            case "SupplierDTO" -> values(o,"id","S-2180","supplierCode","S2180","name","合成供货商","rating",4,
                "materialTypes","PACKAGING","creditLimit",AMOUNT,"currentBalance",AMOUNT,"totalAmount",AMOUNT);
            case "ShipmentRecord" -> values(o,"id","SH-2180","factoryId",FACTORY,"shipmentNumber","SH-2180",
                "customerId","C-2180","productName","合成商品","quantity",17,"unit","kg","unitPrice",AMOUNT,
                "totalAmount",AMOUNT,"shipmentDate",DATE,"status","shipped");
            case "EquipmentDTO" -> values(o,"id","1","equipmentCode","EQ2180","equipmentName","合成设备",
                "purchasePrice",AMOUNT,"purchaseDate",DATE,"status","running");
            case "PurchaseOrder" -> values(o,"id","PO-2180","orderNumber","PO-2180","factoryId",FACTORY,"orderDate",DATE,
                "totalAmount",AMOUNT,"purchasePriceSourceMode","MANUAL","status","COMPLETED",
                "items",List.of(bean(Class.forName(PREFIX+"entity.inventory.PurchaseOrderItem"))));
            case "PurchaseOrderItem" -> values(o,"id",1,"quantity",17,"unitPrice",AMOUNT,"referencePrice",AMOUNT);
            case "ReturnOrder" -> values(o,"id","RO-2180","returnOrderNumber","RO-2180","factoryId",FACTORY,
                "returnDate",DATE,"totalAmount",AMOUNT,"taxAmount",AMOUNT);
            case "InternalTransfer" -> values(o,"id","TR-2180","transferNumber","TR-2180","factoryId",FACTORY,"transferDate",DATE,"totalAmount",AMOUNT);
            case "ProductionBatch" -> values(o,"id",1,"factoryId",FACTORY,"batchNumber","PB-2180",
                "productTypeId","PROD-2180","unit","kg","actualQuantity",11,"plannedQuantity",17,"goodQuantity",10,
                "workerCount",4,"laborCost",AMOUNT,"totalCost",AMOUNT,"unitCost",AMOUNT);
            case "Voucher" -> values(o,"id","V-2180","voucherNumber","V-2180","voucherType","PURCHASE_PAYMENT",
                "status","DRAFT","voucherDate",DATE,"totalDebit",AMOUNT,"totalCredit",AMOUNT,
                "entries",new ArrayList<>(List.of(bean(Class.forName(PREFIX+"entity.finance.VoucherEntry")))));
            case "VoucherEntry" -> values(o,"lineNo",1,"subjectCode","1405","subjectName","合成科目","debit",AMOUNT,"credit",BigDecimal.ZERO);
            case "WorkProcessTaskDTO" -> values(o,"id",1,"status","IN_PROGRESS","processName","合成工序",
                "plannedUnit","kg","plannedQuantity",17,"actualQuantity",11);
            case "Indicator" -> values(o,"id","KITCHEN-2180","code","KITCHEN_PORTIONS","name","厨房备餐份数",
                "category","RESTAURANT","unit","份","lastValue",17);
            case "ProductType" -> values(o,"id","PROD-2180","name","合成预制菜","isActive",true);
            case "BomCostSummaryDTO" -> values(o,"totalCost",AMOUNT,"costUnit","元/盒",
                "materialCosts",List.of(bean(Class.forName(PREFIX+"dto.bom.BomCostSummaryDTO$MaterialCostItem"))));
            case "MaterialCostItem" -> values(o,"materialName","合成包装","materialCategory","PACKAGING",
                "actualQuantity",17,"subtotal",AMOUNT,"unitPrice",AMOUNT);
            default -> {}
        }
        return o;
    }

    static Type typeArg(Type type) {
        if (type instanceof ParameterizedType p) return p.getActualTypeArguments()[0];
        return Object.class;
    }

    static Class<?> typeClass(Type type) {
        if (type instanceof Class<?> c) return c;
        if (type instanceof ParameterizedType p && p.getRawType() instanceof Class<?> c) return c;
        if (type instanceof WildcardType w) return typeClass(w.getUpperBounds()[0]);
        return Object.class;
    }

    static Object answer(org.mockito.invocation.InvocationOnMock inv, Case scenario) throws Throwable {
        Method method = inv.getMethod();
        String name = method.getName();
        Class<?> type = method.getReturnType();
        Type generic = method.getGenericReturnType();
        Class<?> element = typeClass(typeArg(generic));
        if (name.equals("resolve") && type.getSimpleName().equals("Resolution")) {
            var kind = (com.cretas.aims.service.entity.EntityKind) inv.getArgument(1);
            var query = (String) inv.getArgument(2);
            var rows = List.of(new com.cretas.aims.service.entity.FactoryEntityResolver.Candidate("T-1",query,"编码 1",Map.of(),true),
                    new com.cretas.aims.service.entity.FactoryEntityResolver.Candidate("T-2",query,"编码 2",Map.of(),true));
            return new com.cretas.aims.service.entity.FactoryEntityResolver.Resolution(kind,query,rows,List.of(),
                    com.cretas.aims.service.entity.FactoryEntityResolver.SuggestionBasis.NONE);
        }
        if (name.equals("recordAccessForExecution")) {
            return new BusinessRowScope.RecordAccess(List.of(7L), inv.getArgument(2), true);
        }
        if (name.equals("materialReadCatalog")) {
            var kind = com.cretas.aims.service.entity.EntityKind.MATERIAL;
            var one = new com.cretas.aims.service.entity.FactoryEntityResolver.Candidate("T-1","合成原料","编码 1",Map.of(),true);
            var two = new com.cretas.aims.service.entity.FactoryEntityResolver.Candidate("T-2","备选原料","编码 2",Map.of(),true);
            var ctor = type.getDeclaredConstructor(kind.getClass(),Map.class,List.class);
            ctor.setAccessible(true);
            return ctor.newInstance(kind,Map.of("合成原料",List.of(one),"备选原料",List.of(two)),List.of());
        }
        if (type == boolean.class || type == Boolean.class) return name.equals("hasPermission");
        if (type == long.class || type == Long.class) return 7L;
        if (type == int.class || type == Integer.class) return 7;
        if (type == PageResponse.class || type == Page.class) {
            List<?> rows = scenario.variant().equals("empty") ? List.of() : List.of(bean(element));
            return type == PageResponse.class ? PageResponse.of(rows, scenario.label().equals("page2") ? 2 : 1, 10, rows.isEmpty()?0L:21L)
                    : new PageImpl<>(rows);
        }
        if (type == Optional.class) {
            if (name.equals("findByIdAndFactoryId") && element.getSimpleName().equals("ProductionBatch"))
                return Optional.of(bean(element));
            return Optional.empty();
        }
        if (type == List.class || type == Collection.class) {
            if (scenario.variant().equals("empty")) return List.of();
            if (element == Object.class) return List.of();
            if (name.equals("getProductTypesWithBom")) return List.of("PROD-2180");
            if (element.getName().startsWith("java.")) return element == String.class ? List.of("REVIEW") : List.of();
            if (name.equals("getReportsByTask") || name.equals("findByIndicatorIdAndIsActiveTrue")) return List.of();
            return new ArrayList<>(List.of(bean(element)));
        }
        if (type == Set.class) return name.equals("getProductTypesWithBom") ? Set.of("PROD-2180") : Set.of();
        if (type == Map.class) {
            if (name.equals("getCustomerRatingDistribution") || name.equals("getSupplierRatingDistribution"))
                return Map.of(4,7L);
            if (name.equals("getCustomerTypeDistribution")) return Map.of("RESTAURANT",7L);
            if (name.equals("getFinanceReport")) return Map.of("totalRevenue",AMOUNT,"totalCost",AMOUNT,"totalOrders",17);
            if (name.equals("getPurchaseStatistics")) return Map.of("monthlyPurchaseAmount",AMOUNT,"totalOrders",17,"pendingCount",4);
            if (name.equals("getDashboardOverview") && scenario.variant().equals("nested-bom-chart-export")) {
                return dashboardFixture();
            }
            if (name.equals("getDashboard")) return Map.of("date",DATE.toString(),"lines",List.of(Map.of("batchNumber","PB-2180","quantity",17)));
            if (name.toLowerCase(Locale.ROOT).contains("attendance")) return Map.of("totalRecords",17,"normalCount",11);
            return Map.of("total",17L,"active",11L,"count",17L);
        }
        if (type == LocalDate.class) return DATE;
        if (type == BigDecimal.class) return BigDecimal.valueOf(17);
        if (type == String.class) return "REVIEW";
        if (type.getName().startsWith(PREFIX) && !type.isInterface()) return bean(type);
        return Mockito.RETURNS_DEFAULTS.answer(inv);
    }

    static ToolExecutor create(Case scenario) throws Exception {
        Class<?> type = Class.forName(scenario.className());
        Constructor<?> constructor = Arrays.stream(type.getDeclaredConstructors())
                .min(Comparator.comparingInt(Constructor::getParameterCount)).orElseThrow();
        List<Object> dependencies = new ArrayList<>();
        for (Class<?> p : constructor.getParameterTypes()) dependencies.add(mock(p, inv -> answer(inv,scenario)));
        var tool = (ToolExecutor) constructor.newInstance(dependencies.toArray());
        inject(tool,"objectMapper",mapper);
        inject(tool,"priceView",advice);
        for (Class<?> c=type;c!=AbstractTool.class;c=c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers()) || Modifier.isFinal(f.getModifiers())) continue;
                if (!f.getType().getName().startsWith(PREFIX) || f.getName().equals("llmCostScope")) continue;
                f.setAccessible(true);
                if (f.getType() == ArApAmountAccess.class && f.get(tool) == null) { f.set(tool, arApAccess); continue; }
                if (f.get(tool)==null) f.set(tool,mock(f.getType(), inv -> answer(inv,scenario)));
            }
        }
        return tool;
    }

    static JsonNode run(ToolExecutor tool, Case scenario, Actor actor) {
        var context = new HashMap<String,Object>();
        context.put("factoryId",FACTORY);
        context.put("userId",actor.id());
        context.put("userRole",actor.role());
        context.put("businessType","RESTAURANT");
        var identity = actor.type() == null ? null : new AuthenticatedActor(actor.type(),actor.id(),
            actor.type()==AuthenticatedActorType.PLATFORM_ADMIN ? null : FACTORY,actor.role());
        try (var ignored=AuthenticatedActor.trustedAsyncScope(identity)) {
            var call = ToolCall.of("review-"+tool.getToolName(),tool.getToolName(),scenario.args());
            String json = scenario.variant().equals("preview") ? tool.preview(call,context) : tool.execute(call,context);
            return mapper.readTree(json);
        } catch (Exception e) {
            return mapper.createObjectNode().put("exception",e.getClass().getName()).put("message",e.getMessage());
        } finally {
            PriceSensitiveContext.clear();
        }
    }

    static com.cretas.aims.service.execution.ToolPermissionChain chain() throws Exception {
        ToolRbacGuard guard = new ToolRbacGuard();
        inject(guard,"userRepository",users);
        inject(guard,"permissionService",perms);
        ToolRbacEnforcer enforcer = new ToolRbacEnforcer();
        inject(enforcer,"rbacGuard",guard);
        var frontline=mock(com.cretas.aims.service.intent.FrontlineAiWriteGrantService.class);
        return new com.cretas.aims.service.execution.ToolPermissionChain(enforcer,frontline);
    }

    static JsonNode mcp(Case scenario, Actor actor) throws Exception {
        var tool = create(scenario);
        ToolRegistry registry = mock(ToolRegistry.class);
        when(registry.getExecutor(tool.getToolName())).thenReturn(Optional.of(tool));
        when(registry.isToolEnabledForFactory(FACTORY,tool.getToolName())).thenReturn(true);
        String key = "synthetic-local-review-key";
        var server = new MCPServerAdapter(registry,mapper,
            mock(WriteGuardService.class),users,key,FACTORY,
            actor.id().toString(),actor.role(),tool.getToolName());
        var chain = chain();
        inject(server,"toolPermissionChain",chain);
        inject(server,"toolPriceAdvice",advice);
        var request = new MCPProtocol.MCPRequest();
        request.setId("review-2180");
        request.setMethod("tools/call");
        request.setParams(Map.of("name",tool.getToolName(),"arguments",Map.of("materialTypeId","T-1","page",1)));
        var servlet = new org.springframework.mock.web.MockHttpServletRequest();
        var attrs = new org.springframework.web.context.request.ServletRequestAttributes(servlet);
        org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(attrs);
        org.springframework.http.ResponseEntity<?> response;
        try {
            response = server.callTool(request,key);
        } finally {
            org.springframework.web.context.request.RequestContextHolder.resetRequestAttributes();
        }
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        var result = mapper.valueToTree(response.getBody());
        if (result.at("/result/content/0/text").isTextual()) {
            ((ObjectNode)result.at("/result/content/0")).replace("text",mapper.readTree(result.at("/result/content/0/text").textValue()));
        }
        return result;
    }


    // Paths were checked against the declared DTO annotations and the REVIEW-2180 fixtures.
    private static final Map<String, List<String>> REDACTED = Map.ofEntries(
            Map.entry("material_batch_query", List.of("/data/content/0/totalPrice", "/data/content/0/totalValue", "/data/content/0/unitPrice")),
            Map.entry("material_batch_query#page2", List.of("/data/content/0/totalPrice", "/data/content/0/totalValue", "/data/content/0/unitPrice")),
            Map.entry("material_batch_wip_query", List.of("/data/batches/0/totalPrice", "/data/batches/0/totalValue", "/data/batches/0/unitPrice")),
            Map.entry("customer_list", List.of("/data/content/0/currentBalance")),
            Map.entry("customer_active", List.of("/data/customers/0/currentBalance")),
            Map.entry("customer_by_type", List.of("/data/customers/0/currentBalance")),
            Map.entry("supplier_list", List.of("/data/content/0/currentBalance", "/data/content/0/totalAmount")),
            Map.entry("supplier_active", List.of("/data/suppliers/0/currentBalance", "/data/suppliers/0/totalAmount")),
            Map.entry("supplier_by_category", List.of("/data/suppliers/0/currentBalance", "/data/suppliers/0/totalAmount")),
            Map.entry("supplier_search", List.of("/data/suppliers/0/currentBalance", "/data/suppliers/0/totalAmount")),
            Map.entry("supplier_ranking", List.of("/data/ranking/0/supplier/currentBalance", "/data/ranking/0/supplier/totalAmount")),
            Map.entry("equipment_list", List.of("/data/content/0/purchasePrice")),
            Map.entry("equipment_detail", List.of("/data/equipment/purchasePrice")),
            Map.entry("equipment_status_query", List.of("/data/faultEquipment/0/purchasePrice", "/data/idleEquipment/0/purchasePrice", "/data/maintenanceEquipment/0/purchasePrice", "/data/runningEquipment/0/purchasePrice")),
            Map.entry("purchase_order_list", List.of("/data/content/0/items/0/lineAmount", "/data/content/0/items/0/lineAmountWithTax", "/data/content/0/items/0/referencePrice", "/data/content/0/items/0/taxRate", "/data/content/0/items/0/unitPrice", "/data/content/0/purchasePriceSourceMode", "/data/content/0/taxAmount", "/data/content/0/totalAmount")),
            Map.entry("purchase_order_detail", List.of("/data/order/items/0/lineAmount", "/data/order/items/0/lineAmountWithTax", "/data/order/items/0/referencePrice", "/data/order/items/0/taxRate", "/data/order/items/0/unitPrice", "/data/order/purchasePriceSourceMode", "/data/order/taxAmount", "/data/order/totalAmount")),
            Map.entry("purchase_statistics", List.of("/data/monthlyPurchaseAmount")),
            Map.entry("return_order_list", List.of("/data/content/0/taxAmount", "/data/content/0/totalAmount")),
            Map.entry("return_order_detail", List.of("/data/returnOrder/taxAmount", "/data/returnOrder/totalAmount")),
            Map.entry("transfer_list", List.of("/data/content/0/totalAmount")),
            Map.entry("transfer_detail", List.of("/data/transfer/totalAmount")),
            Map.entry("processing_batch_detail", List.of("/data/costData/laborCost", "/data/costData/totalCost", "/data/costData/unitCost")),
            Map.entry("voucher_generate", List.of("/data/data/entries/0/credit", "/data/data/entries/0/debit", "/data/data/totalCredit", "/data/data/totalDebit")),
            Map.entry("shipment_query", List.of("/data/content/0/unitPrice", "/data/content/0/totalAmount")),
            Map.entry("shipment_by_customer", List.of("/data/content/0/unitPrice", "/data/content/0/totalAmount")));
    // SEC-COUNTERPARTY-FIELDS: objects that CounterpartyStatisticsResponse projects for the denied caller.
    private static final Map<String, List<String>> COUNTERPARTY_NOTICE = Map.ofEntries(
            Map.entry("customer_list", List.of("/data/content/0")),
            Map.entry("customer_active", List.of("/data/customers/0")),
            Map.entry("customer_by_type", List.of("/data/customers/0")),
            Map.entry("customer_stats", List.of("/data/overallStatistics")),
            Map.entry("supplier_list", List.of("/data/content/0")),
            Map.entry("supplier_active", List.of("/data/suppliers/0")),
            Map.entry("supplier_by_category", List.of("/data/suppliers/0")),
            Map.entry("supplier_search", List.of("/data/suppliers/0")),
            Map.entry("supplier_ranking", List.of("/data/ranking/0/supplier")));
    private static final Set<String> PAGED =Set.of("material.MaterialBatchQuery", "crm.CustomerList",
            "crm.SupplierList", "equipment.EquipmentList", "purchase.PurchaseOrderList", "returnorder.ReturnOrderList",
            "transfer.TransferList", "processing.ProcessingBatchList", "quality.QualityRecordQuery",
            "quality.QualityCheckQuery", "shipment.ShipmentQuery", "shipment.ShipmentByDate", "shipment.ShipmentByCustomer",
            "alert.AlertActive", "alert.AlertByEquipment", "alert.AlertByLevel", "alert.AlertList", "scale.ScaleListDevices");

    static Stream<Arguments> shapes() {
        return Stream.concat(CASES.stream(), CASES.stream()
                .filter(scenario -> scenario.label().isEmpty() && PAGED.contains(scenario.path())
                        && !Set.of("material.MaterialBatchQuery", "returnorder.ReturnOrderList").contains(scenario.path()))
                .map(scenario -> new Case(scenario.path(), "empty", scenario.args(), "empty")))
                .map(scenario -> Arguments.of(scenario.path() + " " + scenario.label(), scenario));
    }

    private static Map<String, Object> dashboardFixture() throws Exception {
        var entry = bean(Class.forName(PREFIX + "dto.bom.BomCostSummaryDTO$MaterialCostItem"));
        return Map.of("chartConfig", Map.of("dataset", Map.of("source", List.of(entry))),
                "table", Map.of("data", List.of(entry)), "count", 17,
                "summary", Map.of("totalBatches", 17, "activeBatches", 0, "totalAmount", AMOUNT),
                "todayStats", Map.of("todayOutputKg", 23, "unitPrice", AMOUNT));
    }

    // Exercise the original four price paths independently of the snapshot's field allowlist.
    @org.junit.jupiter.api.Test
    void nestedBomPricesAreMaskedWhenSerialized() throws Exception {
        var payload = Map.of("data", dashboardFixture());
        var allowed = mapper.readTree(ToolResultPriceMask.writeSuccess(mapper, "report_dashboard_overview", payload, spec -> true));
        var denied = mapper.readTree(ToolResultPriceMask.writeSuccess(mapper, "report_dashboard_overview", payload, spec -> false));
        for (String path : List.of("/data/data/chartConfig/dataset/source/0/subtotal",
                "/data/data/chartConfig/dataset/source/0/unitPrice",
                "/data/data/table/data/0/subtotal",
                "/data/data/table/data/0/unitPrice")) {
            assertThat(allowed.at(path).decimalValue()).as(path).isEqualByComparingTo(AMOUNT);
            assertThat(denied.at(path).isNull()).as(path).isTrue();
            String quantity = path.substring(0, path.lastIndexOf('/')) + "/actualQuantity";
            assertThat(denied.at(quantity).asInt()).isEqualTo(17);
            assertThat(allowed.at(quantity)).isEqualTo(denied.at(quantity));
        }
    }

    private static void checkSnapshot(JsonNode wire, boolean populated) {
        var snapshot = wire.at("/data/data");
        assertThat(snapshot.size()).isEqualTo(3);
        assertThat(snapshot.has("chartConfig") || snapshot.has("table")).isFalse();
        assertThat(wire.toString()).doesNotContain(AMOUNT.toPlainString());
        assertThat(snapshot.path("summary")).isEqualTo(mapper.valueToTree(populated
                ? Map.of("totalBatches", 17, "activeBatches", 0) : Map.of()));
        assertThat(snapshot.path("todayStats")).isEqualTo(mapper.valueToTree(populated
                ? Map.of("todayOutputKg", 23) : Map.of()));
        String timestamp = wire.at("/data/generatedAt").asText();
        Instant.parse(timestamp);
        String message = snapshot.path("snapshotMessage").asText();
        assertThat(message).contains(timestamp, "生产仪表盘");
        assertThat(wire.at("/data/message").asText()).isEqualTo(message);
        String normalized = message.replace(timestamp, "generated time");
        ((ObjectNode) snapshot).put("snapshotMessage", normalized);
        ((ObjectNode) wire.path("data")).put("message", normalized);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("shapes")
    void registeredRowsPreserveTheirNonPriceValuesAndWireShape(String label, Case scenario) throws Exception {
        var tool = create(scenario);
        JsonNode allowed = run(tool, scenario, ADMIN);
        JsonNode restricted = run(tool, scenario, VIEWER);
        boolean expectedSuccess = !scenario.variant().equals("error");
        assertThat(allowed.path("success").booleanValue()).as("authorized fixture %s: %s", label, allowed)
                .isEqualTo(expectedSuccess);
        assertThat(restricted.path("success").booleanValue()).as("restricted fixture %s: %s", label, restricted)
                .isEqualTo(expectedSuccess);
        assertThat(allowed.has("_priceIndependentToolResult")).isFalse();
        assertThat(restricted.has("_priceIndependentToolResult")).isFalse();
        if ("same-name".equals(scenario.label())) {
            JsonNode choices = restricted.at("/data/_sameName/listed");
            assertThat(choices.isArray()).isTrue();
            assertThat(choices).hasSize(2).allSatisfy(choice ->
                    assertThat(choice.path("summary").isNull()).isTrue());
        }
        if ("report_dashboard_overview".equals(tool.getToolName())) {
            boolean populated = scenario.variant().equals("nested-bom-chart-export");
            checkSnapshot(allowed, populated);
            checkSnapshot(restricted, populated);
        }
        normalizeGeneratedTime(allowed);
        normalizeGeneratedTime(restricted);
        String key = tool.getToolName() + (scenario.label().isEmpty() ? "" : "#" + scenario.label());
        for (String path : REDACTED.getOrDefault(key, List.of())) {
            // Negative reading: the restricted caller really gets no value there (blanked to null, or the
            // advice dropped the key, as it does for purchase line amounts) - never a number.
            var hidden = restricted.at(path);
            assertThat(hidden.isNull() || hidden.isMissingNode())
                    .as("%s restricted %s must be null or absent: %s", label, path, hidden).isTrue();
        }
        for (String row : COUNTERPARTY_NOTICE.getOrDefault(key, List.of())) {
            // ArApAmountAccess projection: denied rows carry a notice, authorized rows do not.
            JsonNode notice = restricted.at(row + "/arApAmountNotice");
            assertThat(notice.isTextual() && !notice.textValue().isBlank())
                    .as("%s restricted %s/arApAmountNotice: %s", label, row, restricted.at(row)).isTrue();
            assertThat(allowed.at(row).has("arApAmountNotice"))
                    .as("%s authorized %s/arApAmountNotice", label, row).isFalse();
            ((ObjectNode) restricted.at(row)).remove("arApAmountNotice");
            if (!key.equals("customer_stats")) {
                // creditLimit follows the same whole-factory decision as currentBalance.
                assertThat(allowed.at(row + "/creditLimit").decimalValue()).as("%s authorized %s/creditLimit", label, row)
                        .isEqualByComparingTo(AMOUNT);
                assertThat(restricted.at(row + "/creditLimit").isNull()).as("%s restricted %s/creditLimit", label, row)
                        .isTrue();
                ((ObjectNode) allowed.at(row)).putNull("creditLimit");
            }
        }
        for (String path : REDACTED.getOrDefault(key, List.of())) {
            var value = allowed.at(path);
            assertThat(value.isMissingNode() || value.isNull()).as("%s authorized %s", label, path).isFalse();
            int separator = path.lastIndexOf('/');
            ((ObjectNode) allowed.at(path.substring(0, separator))).putNull(path.substring(separator + 1));
        }
        if ("purchase_order_list".equals(tool.getToolName())) {
            for (JsonNode row : allowed.at("/data/content")) {
                ((ObjectNode) row).retain("id", "orderNumber", "supplierId", "supplierName", "orderDate", "status", "items");
                for (JsonNode item : row.path("items")) {
                    ((ObjectNode) item).retain("id", "materialTypeId", "quantity", "unit", "receivedQuantity", "quantityToPriceFactor");
                }
            }
        }
        assertThat(restricted).as("expected restricted shape for %s", label).isEqualTo(allowed);
    }

    private static void normalizeGeneratedTime(JsonNode node) {
        if (node instanceof ObjectNode object) {
            if (object.path("generatedAt").isTextual()) object.put("generatedAt", "generated time");
            object.elements().forEachRemaining(ReviewedToolListShapeContractTest::normalizeGeneratedTime);
        } else if (node.isArray()) {
            node.elements().forEachRemaining(ReviewedToolListShapeContractTest::normalizeGeneratedTime);
        }
    }

    static Stream<Arguments> mcpRoles() {
        return Stream.of(Arguments.of(ADMIN, true), Arguments.of(FINANCE, true), Arguments.of(CONFIGURED, true),
                Arguments.of(WAREHOUSE, false), Arguments.of(VIEWER, false));
    }

    @ParameterizedTest
    @MethodSource("mcpRoles")
    void mcpBindsItsAdmittedFactoryPrincipal(Actor actor, boolean visible) throws Exception {
        var wire = mcp(CASES.getFirst(), actor);
        var envelope = wire.at("/result/content/0/text");
        var row = envelope.at("/data/content/0");
        assertThat(envelope.path("success").asBoolean()).isTrue();
        assertThat(envelope.has("_priceIndependentToolResult")).isFalse();
        assertThat(row.path("batchNumber").asText()).isEqualTo(MATERIAL);
        assertThat(row.path("receiptQuantity").asInt()).isEqualTo(17);
        for (String field : List.of("unitPrice", "totalPrice", "totalValue")) {
            assertThat(row.has(field)).as("%s %s", actor.label(), field).isTrue();
            assertThat(row.path(field).isNumber()).as("%s %s", actor.label(), field).isEqualTo(visible);
            if (!visible) assertThat(row.path(field).isNull()).isTrue();
        }
    }

    static Stream<Case> legacyPlatformReads() {
        // SEC-SHIPMENT-READ-GATE-1206: gated, platform actor fail-closed.
        var paths = Set.of("processing.ProcessingBatchDetail", "crm.SupplierList", "crm.SupplierActive",
                "crm.SupplierByCategory", "crm.SupplierSearch", "crm.SupplierRanking");
        return CASES.stream().filter(scenario -> scenario.label().isEmpty() && paths.contains(scenario.path()));
    }

    @ParameterizedTest
    @MethodSource("legacyPlatformReads")
    void trustedLegacyPlatformMasksSupplierAmountsWithoutUsingAFactoryAccount(Case scenario) throws Exception {
        var tool = create(scenario);
        String name = tool.getToolName();
        var registry = mock(ToolRegistry.class);
        when(registry.getExecutor(name)).thenReturn(Optional.of(tool));
        when(registry.isToolEnabledForFactory(FACTORY, name)).thenReturn(true);
        var router = new com.cretas.aims.service.impl.ToolRouterServiceImpl();
        inject(router, "toolRegistry", registry);
        inject(router, "objectMapper", mapper);
        inject(router, "writeGuardService", new WriteGuardService());
        inject(router, "toolPermissionChain", chain());
        var selection = com.cretas.aims.service.ToolRouterService.SelectedTools.builder()
                .tools(List.of(com.cretas.aims.service.ToolRouterService.SelectedTools.SelectedTool.builder()
                        .toolName(name).order(0).build())).build();
        Long distinctPlatformId = 99L;
        Map<String, Object> context = mapper.readValue(scenario.args(), new com.fasterxml.jackson.core.type.TypeReference<>() {});
        context.put("factoryId", FACTORY);
        context.put("userId", distinctPlatformId);
        context.put("userRole", "platform_admin");
        var identity = new AuthenticatedActor(AuthenticatedActorType.PLATFORM_ADMIN, distinctPlatformId,
                null, "platform_admin");
        JsonNode typed;
        try (var scope = AuthenticatedActor.trustedAsyncScope(identity)) {
            typed = mapper.valueToTree(router.executeToolChain(selection, context));
        }
        JsonNode unbound = mapper.valueToTree(router.executeToolChain(selection, context));
        assertThat(typed.path(name).path("success").asBoolean()).isTrue();
        boolean supplierRead = scenario.path().startsWith("crm.Supplier");
        JsonNode factoryResult = null;
        if (supplierRead) {
            Map<String, Object> factoryContext = new HashMap<>(context);
            factoryContext.put("userId", ADMIN.id());
            factoryContext.put("userRole", ADMIN.role());
            var factoryActor = new AuthenticatedActor(ADMIN.type(), ADMIN.id(), FACTORY, ADMIN.role());
            try (var scope = AuthenticatedActor.trustedAsyncScope(factoryActor)) {
                factoryResult = mapper.valueToTree(router.executeToolChain(selection, factoryContext)).path(name);
            }
            assertThat(factoryResult.path("success").asBoolean()).as("%s factory read", name).isTrue();
        }
        for (String path : REDACTED.get(name)) {
            JsonNode platformValue = typed.path(name).at(path);
            if (supplierRead) {
                assertThat(platformValue.isNull()).as("%s %s must be masked for platform", name, path).isTrue();
                JsonNode factoryValue = factoryResult.at(path);
                assertThat(factoryValue.isNumber()).as("%s %s must be visible to factory admin", name, path).isTrue();
                assertThat(factoryValue.decimalValue()).as("%s factory %s", name, path)
                        .isEqualByComparingTo(AMOUNT);
            } else if (name.equals("processing_batch_detail")) {
                assertThat(platformValue.isNull()).as("%s %s requires finance permission", name, path).isTrue();
            } else {
                assertThat(platformValue.isNumber()).as("%s %s", name, path).isTrue();
                assertThat(platformValue.decimalValue()).as("%s %s", name, path).isEqualByComparingTo(AMOUNT);
            }
            assertThat(unbound.path(name).at(path).isNull()).as("%s %s without a typed principal", name, path)
                    .isTrue();
        }
        verify(users, never()).findById(distinctPlatformId);
    }

    static Stream<Case> shipmentCases() {
        return CASES.stream().filter(scenario -> scenario.path().startsWith("shipment."));
    }

    @ParameterizedTest
    @MethodSource("shipmentCases")
    void shipmentReadsFailClosedForPlatformAndAllowFactorySales(Case scenario) throws Exception {
        var tool = create(scenario);
        String name = tool.getToolName();
        var registry = mock(ToolRegistry.class);
        when(registry.getExecutor(name)).thenReturn(Optional.of(tool));
        when(registry.isToolEnabledForFactory(FACTORY, name)).thenReturn(true);
        var router = new com.cretas.aims.service.impl.ToolRouterServiceImpl();
        inject(router, "toolRegistry", registry);
        inject(router, "objectMapper", mapper);
        inject(router, "writeGuardService", new WriteGuardService());
        inject(router, "toolPermissionChain", chain());
        var selection = com.cretas.aims.service.ToolRouterService.SelectedTools.builder()
                .tools(List.of(com.cretas.aims.service.ToolRouterService.SelectedTools.SelectedTool.builder()
                        .toolName(name).order(0).build())).build();
        Map<String, Object> context = mapper.readValue(scenario.args(), new com.fasterxml.jackson.core.type.TypeReference<>() {});
        context.put("factoryId", FACTORY);
        context.put("userId", 99L);
        context.put("userRole", "platform_admin");
        JsonNode denied;
        try (var scope = AuthenticatedActor.trustedAsyncScope(
                new AuthenticatedActor(AuthenticatedActorType.PLATFORM_ADMIN, 99L, null, "platform_admin"))) {
            denied = mapper.valueToTree(router.executeToolChain(selection, context));
        }
        JsonNode result = denied.path(name);
        assertThat(result.path("success").asBoolean()).as("%s: %s", name, denied).isFalse();
        assertThat(result.toString()).doesNotContain("SH-2180");
        for (String field : List.of("unitPrice", "totalAmount")) {
            assertThat(result.findValues(field)).allSatisfy(value -> assertThat(value.isNumber()).isFalse());
        }
        verify(users, never()).findById(99L);

        context.put("userId", SALES.id());
        context.put("userRole", SALES.role());
        JsonNode allowed;
        try (var scope = AuthenticatedActor.trustedAsyncScope(
                new AuthenticatedActor(SALES.type(), SALES.id(), FACTORY, SALES.role()))) {
            allowed = mapper.valueToTree(router.executeToolChain(selection, context));
        }
        assertThat(allowed.path(name).path("success").asBoolean()).as("%s: %s", name, allowed).isTrue();
    }
}
