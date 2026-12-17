package com.cretas.aims.integration;

import com.cretas.aims.config.PermissionInterceptor;
import com.cretas.aims.controller.ProcessingController;
import com.cretas.aims.dto.user.UserDTO;
import com.cretas.aims.entity.*;
import com.cretas.aims.entity.enums.ProductionBatchStatus;
import com.cretas.aims.exception.GlobalExceptionHandler;
import com.cretas.aims.repository.*;
import com.cretas.aims.service.*;
import com.cretas.aims.service.alerts.InventoryLowStockEventPublisher;
import com.cretas.aims.service.impl.ProcessingServiceImpl;
import com.cretas.aims.service.processsecret.ProcessSecretLlmCostScope;
import com.cretas.aims.service.quality.InspectionStageService;
import com.cretas.aims.service.scheduling.SchedulingResourceWriteLock;
import com.cretas.aims.service.warehouse.WarehouseLocationCatalog;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.autoconfigure.security.servlet.SecurityAutoConfiguration;
import org.springframework.boot.autoconfigure.security.servlet.UserDetailsServiceAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaAuditing;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.UUID;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

@SpringBootTest(classes = MaterialIssueIdempotencyPostgresContractTest.Runtime.class,
        webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = {"spring.flyway.enabled=false", "spring.sql.init.mode=never", "spring.jpa.show-sql=false",
                "management.endpoint.health.validate-group-membership=false"})
@ActiveProfiles("test")
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
class MaterialIssueIdempotencyPostgresContractTest {
    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(exclude = {SecurityAutoConfiguration.class, UserDetailsServiceAutoConfiguration.class})
    @EntityScan("com.cretas.aims.entity")
    @EnableJpaAuditing
    @EnableJpaRepositories("com.cretas.aims.repository")
    @Import(ProcessingServiceImpl.class)
    static class Runtime { }

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        ShipmentPrefillPackagingMismatchTransactionContractTest.database(registry);
    }

    @MockBean AIAnalysisService ai;
    @MockBean CacheService cache;
    @MockBean ProcessingStageRecordService stage;
    @MockBean QualityInspectionService quality;
    @MockBean WageRecordTriggerService wage;
    @MockBean SchedulingResourceWriteLock locks;
    @MockBean WarehouseLocationCatalog locations;
    @MockBean InspectionStageService inspections;
    @MockBean InventoryLowStockEventPublisher events;
    @MockBean ProcessSecretLlmCostScope secretScope;
    @Autowired ProcessingService processing;
    @Autowired FactoryRepository factories;
    @Autowired UserRepository users;
    @Autowired ProductTypeRepository products;
    @Autowired ProductionBatchRepository productions;
    @Autowired MaterialBatchRepository materials;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager tx;
    @Autowired ObjectMapper mapper;

    private record Fixture(String factory, Long user, Long production, String material) { }

    private Fixture fixture() {
        return new TransactionTemplate(tx).execute(status -> {
            String suffix = UUID.randomUUID().toString().substring(0, 8);
            String factoryId = "B881-" + suffix;
            Factory factory = new Factory(); factory.setId(factoryId); factory.setName(factoryId); factories.saveAndFlush(factory);
            User user = new User(); user.setFactoryId(factoryId); user.setUsername("u-" + suffix);
            user.setPasswordHash("$2a$10$dummyHashForTesting"); user.setFullName("Tester");
            user.setRoleCode("operator"); user.setIsActive(true); user = users.saveAndFlush(user);
            ProductType product = new ProductType(); product.setFactoryId(factoryId); product.setCode("P-" + suffix);
            product.setName("Product"); product.setUnit("kg"); product.setIsActive(true); product.setCreatedBy(user.getId());
            product = products.saveAndFlush(product);
            ProductionBatch production = new ProductionBatch(); production.setFactoryId(factoryId);
            production.setBatchNumber("P-" + suffix); production.setProductTypeId(product.getId());
            production.setQuantity(BigDecimal.TEN); production.setUnit("kg"); production.setStatus(ProductionBatchStatus.PLANNED);
            production.setCreatedBy(user.getId()); production = productions.saveAndFlush(production);
            MaterialBatch material = new MaterialBatch(); material.setId("M-" + suffix); material.setFactoryId(factoryId);
            material.setBatchNumber("M-" + suffix); material.setReceiptDate(LocalDate.now()); material.setWarehouseId("WH-TEST");
            material.setReceiptQuantity(BigDecimal.TEN); material.setUsedQuantity(BigDecimal.ZERO); material.setReservedQuantity(BigDecimal.ZERO);
            material.setQuantityUnit("kg"); material.setCreatedBy(user.getId()); material = materials.saveAndFlush(material);
            return new Fixture(factoryId, user.getId(), production.getId(), material.getId());
        });
    }

    private MockMvc mvc(boolean allowed) {
        PermissionService permissions = mock(PermissionService.class);
        when(permissions.hasAnyPermission(any(User.class), eq("production:read_write"))).thenReturn(allowed);
        MobileService mobile = mock(MobileService.class);
        when(mobile.getUserFromToken(anyString())).thenAnswer(call -> {
            String token = call.getArgument(0);
            UserDTO user = mock(UserDTO.class); when(user.getId()).thenReturn(Long.valueOf(token)); return user;
        });
        ProcessingController controller = new ProcessingController(processing, mobile, null, null, null, null, null, null);
        return MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(new GlobalExceptionHandler())
                .addInterceptors(new PermissionInterceptor(permissions, users, mapper)).build();
    }

    private MvcResult submit(MockMvc mvc, Fixture f, String key, int quantity) throws Exception {
        var request = post("/api/mobile/{factory}/processing/batches/{batch}/material-consumption", f.factory, f.production)
                .requestAttr("userId", f.user).header("Authorization", "Bearer " + f.user)
                .contentType(MediaType.APPLICATION_JSON)
                .content("[{\"materialBatchId\":\"" + f.material + "\",\"quantity\":" + quantity + "}]");
        if (key != null) request.header("Idempotency-Key", key);
        return mvc.perform(request).andReturn();
    }

    private void counts(Fixture f, int used, int rows) {
        assertThat(jdbc.queryForObject("select used_quantity from material_batches where id=?", BigDecimal.class, f.material))
                .isEqualByComparingTo(BigDecimal.valueOf(used));
        assertThat(jdbc.queryForObject("select count(*) from material_consumptions where factory_id=? and batch_id=?", Integer.class, f.factory, f.material))
                .isEqualTo(rows);
    }

    @Test
    void sequentialReplayAndMismatch() throws Exception {
        Fixture f = fixture(); MockMvc mvc = mvc(true);
        MvcResult first = submit(mvc, f, "same", 1), replay = submit(mvc, f, "same", 1);
        assertThat(first.getResponse().getStatus()).isEqualTo(200);
        assertThat(replay.getResponse().getStatus()).isEqualTo(200);
        counts(f, 1, 1);
        assertThat(replay.getResponse().getContentAsString()).isEqualTo(first.getResponse().getContentAsString());
        assertThat(submit(mvc, f, "same", 2).getResponse().getStatus()).isEqualTo(409);
        counts(f, 1, 1);
    }

    @Test
    void concurrentReplayDeductsOnce() throws Exception {
        Fixture f = fixture(); MockMvc mvc = mvc(true);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Callable<MvcResult> call = () -> { start.await(); return submit(mvc, f, "race", 1); };
            Future<MvcResult> a = pool.submit(call), b = pool.submit(call); start.countDown();
            MvcResult first = a.get(60, TimeUnit.SECONDS), second = b.get(60, TimeUnit.SECONDS);
            assertThat(first.getResponse().getStatus()).isEqualTo(200);
            assertThat(second.getResponse().getStatus()).isEqualTo(200);
            counts(f, 1, 1);
            assertThat(second.getResponse().getContentAsString()).isEqualTo(first.getResponse().getContentAsString());
        } finally { pool.shutdownNow(); }
    }

    @Test
    void distinctKeysAndLegacyCallsDeductTwice() throws Exception {
        MockMvc mvc = mvc(true); Fixture keys = fixture(), legacy = fixture();
        assertThat(submit(mvc, keys, "a", 1).getResponse().getStatus()).isEqualTo(200);
        assertThat(submit(mvc, keys, "b", 1).getResponse().getStatus()).isEqualTo(200); counts(keys, 2, 2);
        assertThat(submit(mvc, legacy, null, 1).getResponse().getStatus()).isEqualTo(200);
        assertThat(submit(mvc, legacy, null, 1).getResponse().getStatus()).isEqualTo(200); counts(legacy, 2, 2);
    }

    @Test
    void rollbackCanRetryAndFactoriesAndPermissionsAreIndependent() throws Exception {
        MockMvc mvc = mvc(true); Fixture first = fixture(), second = fixture();
        assertThat(submit(mvc, first, "retry", 11).getResponse().getStatus()).isEqualTo(409); counts(first, 0, 0);
        jdbc.update("update material_batches set receipt_quantity=20 where id=?", first.material);
        assertThat(submit(mvc, first, "retry", 11).getResponse().getStatus()).isEqualTo(200); counts(first, 11, 1);
        assertThat(submit(mvc, second, "retry", 1).getResponse().getStatus()).isEqualTo(200); counts(second, 1, 1);
        assertThat(submit(mvc(false), first, "retry", 11).getResponse().getStatus()).isEqualTo(403); counts(first, 11, 1);
    }
}
