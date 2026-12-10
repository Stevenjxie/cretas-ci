package com.cretas.aims.controller;

import com.cretas.aims.config.PermissionInterceptor;
import com.cretas.aims.config.PriceSensitiveContextFilter;
import com.cretas.aims.dto.user.UserDTO;
import com.cretas.aims.entity.Customer;
import com.cretas.aims.entity.Supplier;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.config.FactoryModuleConfig;
import com.cretas.aims.entity.enums.CreditStatus;
import com.cretas.aims.exception.GlobalExceptionHandler;
import com.cretas.aims.mapper.CustomerMapper;
import com.cretas.aims.mapper.SupplierMapper;
import com.cretas.aims.repository.CustomerRepository;
import com.cretas.aims.repository.RoleDefinitionRepository;
import com.cretas.aims.repository.SupplierRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.config.FactoryModuleConfigRepository;
import com.cretas.aims.repository.permission.PlatformRolePermissionRepository;
import com.cretas.aims.security.ArApAmountAccess;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.security.BusinessRowScope;
import com.cretas.aims.security.CounterpartyAmountWriteGate;
import com.cretas.aims.security.DataScopeResolver;
import com.cretas.aims.security.PriceFieldResponseAdvice;
import com.cretas.aims.security.PriceSensitiveSerializerModifier;
import com.cretas.aims.security.PriceVisibility;
import com.cretas.aims.service.MobileService;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.canvas.ThresholdKeys;
import com.cretas.aims.service.canvas.ThresholdResolverService;
import com.cretas.aims.service.impl.CustomerServiceImpl;
import com.cretas.aims.service.impl.PermissionServiceImpl;
import com.cretas.aims.service.impl.SupplierServiceImpl;
import com.cretas.aims.service.supplier.SupplierImportService;
import com.cretas.aims.utils.ExcelUtil;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * SEC-CREDIT-WRITE-AMOUNT-1202 (B577): writing a counterparty's credit limit / balance / credit status needs the
 * same whole-factory AR/AP amount view that reading them needs. A request that changes one of them without that
 * view is refused as a whole (403 naming the missing grant, nothing stored); absent or unchanged values save
 * normally; privileged and platform accounts still write.
 *
 * <p>Real HTTP through MockMvc into the real {@link CustomerController} / {@link SupplierController} with the real
 * {@link PermissionInterceptor}, {@link ArApAmountAccess}, {@link CustomerServiceImpl}, {@link SupplierServiceImpl}
 * and the real mappers and Excel parser; repositories and JDBC are mocked. The repository hands back one stored
 * entity instance, so "nothing stored" is read off that instance (every field) plus {@code save} never called.</p>
 */
class CounterpartyAmountWriteGateContractTest {
    private static final String FACTORY = "B577-LOCAL";
    private static final String BASE = "/api/mobile/" + FACTORY;

    private final UserRepository users = mock(UserRepository.class);
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final ThresholdResolverService thresholds = mock(ThresholdResolverService.class);
    private final CustomerRepository customerRepo = mock(CustomerRepository.class);
    private final SupplierRepository supplierRepo = mock(SupplierRepository.class);
    private final ExcelUtil excel = new ExcelUtil();
    private final ObjectMapper reader = new ObjectMapper();
    private MockMvc mvc;
    private Customer storedCustomer;
    private Supplier storedSupplier;
    private AuthenticatedActor sales;
    private AuthenticatedActor procurement;
    private AuthenticatedActor finance;
    private AuthenticatedActor platform;

    @BeforeEach
    void setUp() {
        sales = actor(1L, "sales_manager");
        procurement = actor(2L, "procurement_manager");
        finance = actor(4L, "finance_manager");
        platform = new AuthenticatedActor(AuthenticatedActorType.PLATFORM_ADMIN, 900L, null, "platform_admin");
        when(jdbc.queryForObject(anyString(), eq(String.class), eq(FACTORY), anyString())).thenReturn("ALL");

        var permissions = new PermissionServiceImpl();
        var factoryConfig = new FactoryModuleConfig();
        factoryConfig.setFactoryId(FACTORY);
        factoryConfig.setRoleModuleOverride(Map.of(
                "sales_manager", Map.of("sales", "rw", "finance", "-"),
                "procurement_manager", Map.of("procurement", "rw", "finance", "-"),
                "finance_manager", Map.of("finance", "rw")));
        var factoryPermissions = mock(FactoryModuleConfigRepository.class);
        when(factoryPermissions.findByFactoryIdAndConfigVersion(FACTORY, 1)).thenReturn(List.of(factoryConfig));
        ReflectionTestUtils.setField(permissions, "factoryConfigRepo", factoryPermissions);
        ReflectionTestUtils.setField(permissions, "platformRepo", mock(PlatformRolePermissionRepository.class));
        ReflectionTestUtils.setField(permissions, "thresholdResolver", thresholds);
        // Sales and procurement may edit counterparties but are outside the AR/AP amount grant list.
        when(thresholds.getString(FACTORY, ThresholdKeys.FINANCE_PERMISSION_AR_AP_AMOUNT_VIEW, null)).thenReturn("");
        var scopes = new DataScopeResolver(users, mock(RoleDefinitionRepository.class), jdbc);
        var amounts = new ArApAmountAccess(new PriceVisibility(permissions), users, scopes);
        var rowScope = new BusinessRowScope(scopes, jdbc);
        var json = new ObjectMapper().registerModule(new JavaTimeModule()).registerModule(new SimpleModule("price-sensitive")
                .setSerializerModifier(new PriceSensitiveSerializerModifier()));
        var priceAdvice = new PriceFieldResponseAdvice();
        ReflectionTestUtils.setField(priceAdvice, "permissionService", permissions);
        ReflectionTestUtils.setField(priceAdvice, "userRepository", users);

        storedCustomer = customer();
        storedSupplier = supplier();
        when(customerRepo.findByIdAndFactoryId("C1", FACTORY)).thenAnswer(i -> Optional.of(storedCustomer));
        when(customerRepo.save(any(Customer.class))).thenAnswer(i -> i.getArgument(0));
        when(customerRepo.saveAndFlush(any(Customer.class))).thenAnswer(i -> i.getArgument(0));
        when(supplierRepo.findByIdAndFactoryId("S1", FACTORY)).thenAnswer(i -> Optional.of(storedSupplier));
        when(supplierRepo.save(any(Supplier.class))).thenAnswer(i -> i.getArgument(0));

        var customerService = new CustomerServiceImpl(customerRepo, new CustomerMapper(), excel);
        ReflectionTestUtils.setField(customerService, "dataScopeResolver", scopes);
        ReflectionTestUtils.setField(customerService, "businessRowScope", rowScope);
        ReflectionTestUtils.setField(customerService, "arApAmountAccess", amounts);
        var supplierService = new SupplierServiceImpl(supplierRepo, new SupplierMapper(), excel);
        ReflectionTestUtils.setField(supplierService, "arApAmountAccess", amounts);

        var mobile = mock(MobileService.class);
        when(mobile.getUserFromToken(anyString())).thenReturn(UserDTO.builder().id(1L).build());
        var customerController = new CustomerController(customerService, mobile, null, null);
        ReflectionTestUtils.setField(customerController, "arApAmountAccess", amounts);
        ReflectionTestUtils.setField(customerController, "counterpartyRowScope", rowScope);
        var supplierController = new SupplierController(supplierService, mobile, null,
                mock(SupplierImportService.class), json);
        ReflectionTestUtils.setField(supplierController, "arApAmountAccess", amounts);
        ReflectionTestUtils.setField(supplierController, "counterpartyRowScope", rowScope);
        mvc = MockMvcBuilders.standaloneSetup(customerController, supplierController)
                .setControllerAdvice(priceAdvice, new GlobalExceptionHandler())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(json))
                .addFilters(new PriceSensitiveContextFilter())
                .addInterceptors(new PermissionInterceptor(permissions, users, json))
                .build();
    }

    // ================================================================== customer PUT /customers/{id}

    @Test
    void customerPutChangingCreditLimitWithoutAmountViewIsRefusedWholeAndStoresNothing() throws Exception {
        MockHttpServletResponse response = send(put(BASE + "/customers/C1").contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"改了名\",\"phone\":\"13911112222\",\"creditLimit\":12345}"), sales);
        assertDenied(response, "信用额度");
        assertCustomerUntouched();
    }

    @Test
    void customerPutChangingCreditStatusWithoutAmountViewIsRefused() throws Exception {
        MockHttpServletResponse response = send(put(BASE + "/customers/C1").contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"改了名\",\"creditStatus\":\"SUSPENDED\"}"), sales);
        assertDenied(response, "信用状态");
        assertCustomerUntouched();
    }

    @Test
    void customerPutWithAbsentOrUnchangedAmountFieldsSavesNormallyWithoutAmountView() throws Exception {
        // echo of the stored values (different scale, same amount) is not a write
        okData(send(put(BASE + "/customers/C1").contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"新名字\",\"creditLimit\":200.00,\"creditStatus\":\"WARNING\"}"), sales));
        assertThat(storedCustomer.getName()).isEqualTo("新名字");
        assertThat(storedCustomer.getCreditLimit()).isEqualByComparingTo("200");
        assertThat(storedCustomer.getCreditStatus()).isEqualTo(CreditStatus.WARNING);
        okData(send(put(BASE + "/customers/C1").contentType(MediaType.APPLICATION_JSON)
                .content("{\"phone\":\"13900001111\",\"creditLimit\":null}"), sales));
        assertThat(storedCustomer.getPhone()).isEqualTo("13900001111");
        assertThat(storedCustomer.getCreditLimit()).isEqualByComparingTo("200");
        verify(customerRepo, times(2)).save(any(Customer.class));
    }

    @Test
    void customerPutByFinanceAndPlatformWritesTheAmountFields() throws Exception {
        okData(send(put(BASE + "/customers/C1").contentType(MediaType.APPLICATION_JSON)
                .content("{\"creditLimit\":12345,\"creditStatus\":\"SUSPENDED\"}"), finance));
        assertThat(storedCustomer.getCreditLimit()).isEqualByComparingTo("12345");
        assertThat(storedCustomer.getCreditStatus()).isEqualTo(CreditStatus.SUSPENDED);
        okData(send(put(BASE + "/customers/C1").contentType(MediaType.APPLICATION_JSON)
                .content("{\"creditLimit\":777}"), platform));
        assertThat(storedCustomer.getCreditLimit()).isEqualByComparingTo("777");
    }

    // P2-3: an App installed before the OTA sends the hidden credit limit back as 0 on every profile save.

    @Test
    void customerPutOldAppZeroEchoWithoutAmountViewSavesAndKeepsTheStoredLimit() throws Exception {
        storedCustomer.setCreditLimit(new BigDecimal("5000"));
        okData(send(put(BASE + "/customers/C1").contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"老App改名\",\"phone\":\"13911113333\",\"creditLimit\":0}"), sales));
        assertThat(storedCustomer.getName()).isEqualTo("老App改名");
        assertThat(storedCustomer.getPhone()).isEqualTo("13911113333");
        assertThat(storedCustomer.getCreditLimit()).as("0 from a caller without the amount view leaves the limit")
                .isEqualByComparingTo("5000");
        verify(customerRepo, times(1)).save(any(Customer.class));
    }

    @Test
    void customerPutZeroLimitDoesNotCoverACreditStatusChangeWithoutAmountView() throws Exception {
        MockHttpServletResponse response = send(put(BASE + "/customers/C1").contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"改了名\",\"creditLimit\":0,\"creditStatus\":\"SUSPENDED\"}"), sales);
        assertDenied(response, "信用状态");
        assertThat(body(response)).doesNotContain("信用额度");
        assertCustomerUntouched();
    }

    @Test
    void customerPutZeroLimitByFinanceWritesZero() throws Exception {
        storedCustomer.setCreditLimit(new BigDecimal("5000"));
        okData(send(put(BASE + "/customers/C1").contentType(MediaType.APPLICATION_JSON)
                .content("{\"creditLimit\":0}"), finance));
        assertThat(storedCustomer.getCreditLimit()).isEqualByComparingTo("0");
    }

    @Test
    void ownersScopedAmountViewIsNotEnoughAndTheMessageSaysWhy() throws Exception {
        // sales gets the AR/AP grant back but only a SELF ledger scope: reads stay hidden, so writes are refused
        when(thresholds.getString(FACTORY, ThresholdKeys.FINANCE_PERMISSION_AR_AP_AMOUNT_VIEW, null))
                .thenReturn("sales_manager");
        when(jdbc.queryForObject(anyString(), eq(String.class), eq(FACTORY), eq("sales_manager"))).thenReturn("SELF");
        MockHttpServletResponse response = send(put(BASE + "/customers/C1").contentType(MediaType.APPLICATION_JSON)
                .content("{\"creditLimit\":12345}"), sales);
        assertThat(response.getStatus()).as(body(response)).isEqualTo(403);
        assertThat(body(response)).contains("全厂往来数据范围").contains("信用额度");
        assertCustomerUntouched();
    }

    // ================================================================== customer credit-limit / balance

    @Test
    void customerCreditLimitEndpointIsGated() throws Exception {
        assertDenied(send(put(BASE + "/customers/C1/credit-limit").param("creditLimit", "999"), sales), "信用额度");
        assertCustomerUntouched();
        // same value is not a write
        okData(send(put(BASE + "/customers/C1/credit-limit").param("creditLimit", "200"), sales));
        okData(send(put(BASE + "/customers/C1/credit-limit").param("creditLimit", "999"), finance));
        assertThat(storedCustomer.getCreditLimit()).isEqualByComparingTo("999");
    }

    @Test
    void customerBalanceEndpointRejectsEvenFinanceWrites() throws Exception {
        for (var actor : List.of(finance, sales)) {
            var response = send(put(BASE + "/customers/C1/balance").param("balance", "-5000"), actor);
            assertThat(response.getStatus()).isEqualTo(400);
            assertThat(body(response)).contains("CUSTOMER_BALANCE_DIRECT_WRITE_DISABLED", "余额调整",
                    "POST /finance/adjustment");
            assertCustomerUntouched();
        }
    }

    // ================================================================== customer create / imports

    @Test
    void customerCreateWithACreditLimitNeedsTheAmountView() throws Exception {
        String withLimit = "{\"name\":\"新客户\",\"contactPerson\":\"王\",\"phone\":\"13900002222\",\"creditLimit\":5000}";
        assertDenied(send(post(BASE + "/customers").header("Authorization", "Bearer t")
                .contentType(MediaType.APPLICATION_JSON).content(withLimit), sales), "信用额度");
        verify(customerRepo, never()).save(any(Customer.class));

        // 0 / absent / NORMAL are the create defaults
        okData(send(post(BASE + "/customers").header("Authorization", "Bearer t").contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"新客户\",\"contactPerson\":\"王\",\"phone\":\"13900002222\",\"creditLimit\":0,"
                        + "\"creditStatus\":\"NORMAL\"}"), sales));
        verify(customerRepo, times(1)).save(any(Customer.class));

        JsonNode created = okData(send(post(BASE + "/customers").header("Authorization", "Bearer t")
                .contentType(MediaType.APPLICATION_JSON).content(withLimit), finance));
        assertThat(created.path("creditLimit").decimalValue()).isEqualByComparingTo("5000");
    }

    @Test
    void customerJsonImportIsRefusedAsABatchWhenOneRowWritesAnAmount() throws Exception {
        String rows = "[{\"name\":\"甲\",\"phone\":\"13900003333\"},{\"name\":\"乙\",\"phone\":\"13900004444\","
                + "\"creditLimit\":800}]";
        assertDenied(send(post(BASE + "/customers/import/json").header("Authorization", "Bearer t")
                .contentType(MediaType.APPLICATION_JSON).content(rows), sales), "信用额度");
        verify(customerRepo, never()).save(any(Customer.class));

        JsonNode imported = okData(send(post(BASE + "/customers/import/json").header("Authorization", "Bearer t")
                .contentType(MediaType.APPLICATION_JSON)
                .content("[{\"name\":\"甲\",\"phone\":\"13900003333\"}]"), sales));
        assertThat(imported.size()).isEqualTo(1);
    }

    @Test
    void customerExcelBalanceRejectsWholeBatchIncludingZero() throws Exception {
        var response = send(multipart(BASE + "/customers/import").file(customerExcel(0)), finance);
        assertThat(response.getStatus()).isEqualTo(400);
        assertThat(body(response)).contains("第3行", "当前余额", "POST /finance/adjustment");
        verify(customerRepo, never()).saveAndFlush(any(Customer.class));
    }

    @Test
    void customerExcelTextBalanceAlsoRejectsWholeBatch() throws Exception {
        var response = send(multipart(BASE + "/customers/import").file(customerExcel("旧余额")), finance);
        assertThat(response.getStatus()).isEqualTo(400);
        assertThat(body(response)).contains("第3行", "当前余额", "POST /finance/adjustment");
        verify(customerRepo, never()).saveAndFlush(any(Customer.class));
    }

    @Test
    void customerExcelBlankBalanceRetainsCreditLimitPermissionCheck() throws Exception {
        var file = customerExcel(null);
        assertDenied(send(multipart(BASE + "/customers/import").file(file), sales), "信用额度");
        verify(customerRepo, never()).saveAndFlush(any(Customer.class));
        JsonNode privileged = okData(send(multipart(BASE + "/customers/import").file(file), finance));
        assertThat(privileged.path("successCount").asInt()).as(privileged.toString()).isEqualTo(2);
        assertThat(privileged.path("failureCount").asInt()).isZero();
        assertThat(privileged.path("successData").get(1).path("name").asText()).isEqualTo("表内乙");
        assertThat(privileged.path("successData").get(1).path("creditLimit").decimalValue()).isEqualByComparingTo("1000");
    }

    private MockMultipartFile customerExcel(Object balance) throws Exception {
        try (var workbook = new XSSFWorkbook(); var bytes = new ByteArrayOutputStream()) {
            var sheet = workbook.createSheet();
            var head = sheet.createRow(0);
            head.createCell(1).setCellValue("客户名称");
            head.createCell(9).setCellValue("信用额度");
            head.createCell(10).setCellValue("当前余额");
            sheet.createRow(1).createCell(1).setCellValue("表内甲");
            var row = sheet.createRow(2);
            row.createCell(1).setCellValue("表内乙");
            row.createCell(9).setCellValue(1000);
            if (balance instanceof Number number) {
                row.createCell(10).setCellValue(number.doubleValue());
            } else if (balance instanceof String value) {
                row.createCell(10).setCellValue(value);
            }
            workbook.write(bytes);
            return new MockMultipartFile("file", "customers.xlsx",
                    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", bytes.toByteArray());
        }
    }

    // ================================================================== supplier PUT /suppliers/{id}

    @Test
    void supplierPutChangingCreditLimitWithoutAmountViewIsRefusedInsteadOfSilentlyDropped() throws Exception {
        MockHttpServletResponse response = send(put(BASE + "/suppliers/S1").contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"供应商改名\",\"creditLimit\":12345}"), procurement);
        assertDenied(response, "信用额度");
        assertSupplierUntouched();
    }

    @Test
    void supplierPutOldAppZeroEchoWithoutAmountViewSavesAndKeepsTheStoredLimit() throws Exception {
        storedSupplier.setCreditLimit(new BigDecimal("5000"));
        okData(send(put(BASE + "/suppliers/S1").contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"老App供应商\",\"phone\":\"13700003333\",\"creditLimit\":0}"), procurement));
        assertThat(storedSupplier.getName()).isEqualTo("老App供应商");
        assertThat(storedSupplier.getPhone()).isEqualTo("13700003333");
        assertThat(storedSupplier.getCreditLimit()).as("0 from a caller without the amount view leaves the limit")
                .isEqualByComparingTo("5000");
        // the exact P2-3 case: a row created without a limit (null) stays null, not 0
        storedSupplier.setCreditLimit(null);
        okData(send(put(BASE + "/suppliers/S1").contentType(MediaType.APPLICATION_JSON)
                .content("{\"phone\":\"13700004444\",\"creditLimit\":0.00}"), procurement));
        assertThat(storedSupplier.getPhone()).isEqualTo("13700004444");
        assertThat(storedSupplier.getCreditLimit()).isNull();
        verify(supplierRepo, times(2)).save(any(Supplier.class));
    }

    @Test
    void supplierPutZeroLimitByFinanceWritesZero() throws Exception {
        storedSupplier.setCreditLimit(new BigDecimal("5000"));
        okData(send(put(BASE + "/suppliers/S1").contentType(MediaType.APPLICATION_JSON)
                .content("{\"creditLimit\":0}"), finance));
        assertThat(storedSupplier.getCreditLimit()).isEqualByComparingTo("0");
    }

    @Test
    void supplierPutWithAbsentOrUnchangedCreditLimitSavesAndBankFieldsStayDropped() throws Exception {
        okData(send(put(BASE + "/suppliers/S1").contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"供应商改名\",\"creditLimit\":500.0,\"bankAccount\":\"0000\"}"), procurement));
        assertThat(storedSupplier.getName()).isEqualTo("供应商改名");
        assertThat(storedSupplier.getCreditLimit()).isEqualByComparingTo("500");
        assertThat(storedSupplier.getBankAccount()).isEqualTo("6222000011112222");
        okData(send(put(BASE + "/suppliers/S1").contentType(MediaType.APPLICATION_JSON)
                .content("{\"phone\":\"13700001111\"}"), procurement));
        assertThat(storedSupplier.getPhone()).isEqualTo("13700001111");
        verify(supplierRepo, times(2)).save(any(Supplier.class));
    }

    @Test
    void supplierPutByFinanceWritesTheCreditLimit() throws Exception {
        okData(send(put(BASE + "/suppliers/S1").contentType(MediaType.APPLICATION_JSON)
                .content("{\"creditLimit\":8888}"), finance));
        assertThat(storedSupplier.getCreditLimit()).isEqualByComparingTo("8888");
    }

    @Test
    void supplierCreditLimitEndpointAndCreateAreGated() throws Exception {
        assertDenied(send(put(BASE + "/suppliers/S1/credit-limit").param("creditLimit", "999"), procurement), "信用额度");
        assertSupplierUntouched();
        okData(send(put(BASE + "/suppliers/S1/credit-limit").param("creditLimit", "999"), finance));
        assertThat(storedSupplier.getCreditLimit()).isEqualByComparingTo("999");

        String create = "{\"name\":\"新供应商\",\"contactPerson\":\"赵\",\"phone\":\"13600001111\","
                + "\"address\":\"杭州市西湖区一号\",\"creditLimit\":%s}";
        clearInvocations(supplierRepo);
        assertDenied(send(post(BASE + "/suppliers").header("Authorization", "Bearer t")
                .contentType(MediaType.APPLICATION_JSON).content(create.formatted("3000")), procurement), "信用额度");
        verify(supplierRepo, never()).save(any(Supplier.class));
        okData(send(post(BASE + "/suppliers").header("Authorization", "Bearer t")
                .contentType(MediaType.APPLICATION_JSON).content(create.formatted("0")), procurement));
        verify(supplierRepo, times(1)).save(any(Supplier.class));
    }

    // ================================================================== helpers

    private void assertDenied(MockHttpServletResponse response, String fieldLabel) throws Exception {
        String body = body(response);
        assertThat(response.getStatus()).as(body).isEqualTo(403);
        JsonNode node = reader.readTree(body);
        assertThat(node.path("success").asBoolean(true)).as(body).isFalse();
        // names the field and the missing grants, from the same constants the read side checks
        assertThat(node.path("message").asText()).as(body).contains(fieldLabel)
                .contains(PriceFieldResponseAdvice.PRICE_VIEW_PERMISSION)
                .contains(PermissionService.FINANCE_READ_PERMISSION)
                .contains(PermissionService.AR_AP_AMOUNT_VIEW_PERMISSION);
        assertThat(body).contains(CounterpartyAmountWriteGate.ERROR_CODE);
    }

    private void assertCustomerUntouched() {
        var pristine = customer();
        assertThat(storedCustomer).usingRecursiveComparison().isEqualTo(pristine);
        verify(customerRepo, never()).save(any(Customer.class));
        verify(customerRepo, never()).saveAndFlush(any(Customer.class));
    }

    private void assertSupplierUntouched() {
        var pristine = supplier();
        assertThat(storedSupplier).usingRecursiveComparison().isEqualTo(pristine);
        verify(supplierRepo, never()).save(any(Supplier.class));
    }

    private MockHttpServletResponse send(MockHttpServletRequestBuilder request, AuthenticatedActor actor)
            throws Exception {
        MockHttpServletResponse response = mvc.perform(request.requestAttr("userId", actor.id())
                .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor)).andReturn().getResponse();
        System.out.println("AMOUNT-WRITE|" + actor.role() + "|" + response.getStatus() + "|" + body(response));
        return response;
    }

    private JsonNode okData(MockHttpServletResponse response) throws Exception {
        assertThat(response.getStatus()).as(body(response)).isEqualTo(200);
        JsonNode node = reader.readTree(body(response));
        assertThat(node.path("success").asBoolean()).as(node.toString()).isTrue();
        return node.path("data");
    }

    private static String body(MockHttpServletResponse response) throws Exception {
        return response.getContentAsString(StandardCharsets.UTF_8);
    }

    private static Customer customer() {
        var c = new Customer();
        c.setId("C1");
        c.setFactoryId(FACTORY);
        c.setName("客户甲");
        c.setPhone("13800001111");
        c.setCreatedBy(1L);
        c.setCreditLimit(new BigDecimal("200"));
        c.setCurrentBalance(new BigDecimal("42"));
        c.setCreditStatus(CreditStatus.WARNING);
        return c;
    }

    private static Supplier supplier() {
        var s = new Supplier();
        s.setId("S1");
        s.setFactoryId(FACTORY);
        s.setName("供应商乙");
        s.setContactPerson("钱");
        s.setPhone("13700000000");
        s.setAddress("杭州市余杭区二号");
        s.setCreditLimit(new BigDecimal("500"));
        s.setCurrentBalance(new BigDecimal("77"));
        s.setBankName("工行");
        s.setBankAccount("6222000011112222");
        s.setTaxNumber("TAX-1");
        s.setCreatedBy(2L);
        return s;
    }

    private AuthenticatedActor actor(long id, String role) {
        var user = new User();
        user.setId(id);
        user.setRoleCode(role);
        user.setFactoryId(FACTORY);
        user.setIsActive(true);
        when(users.findById(id)).thenReturn(Optional.of(user));
        when(users.findByIdAndFactoryId(id, FACTORY)).thenReturn(Optional.of(user));
        return new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, id, FACTORY, role);
    }
}
