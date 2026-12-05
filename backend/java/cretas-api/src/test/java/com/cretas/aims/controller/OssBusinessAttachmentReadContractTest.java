package com.cretas.aims.controller;

import com.aliyun.oss.OSS;
import com.cretas.aims.config.OssConfig;
import com.cretas.aims.entity.Attachment;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.exception.GlobalExceptionHandler;
import com.cretas.aims.i18n.RequestLocaleContext;
import com.cretas.aims.dto.customer.CustomerDTO;
import com.cretas.aims.repository.AttachmentRepository;
import com.cretas.aims.repository.CustomerTrackingRecordRepository;
import com.cretas.aims.repository.ProductionReportRepository;
import com.cretas.aims.repository.RoleDefinitionRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.inventory.PurchaseOrderRepository;
import com.cretas.aims.repository.inventory.SalesOrderSuppliedMaterialRequirementRepository;
import com.cretas.aims.security.AttachmentPermissionResolver;
import com.cretas.aims.security.AttachmentRecordReadAccess;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.security.DataScopeResolver;
import com.cretas.aims.service.CustomerService;
import com.cretas.aims.service.finance.InvoiceService;
import com.cretas.aims.service.finance.PaymentRecordService;
import com.cretas.aims.service.inventory.SalesService;
import com.cretas.aims.service.inventory.PurchaseService;
import com.cretas.aims.service.attachment.AttachmentObjectScope;
import com.cretas.aims.service.attachment.impl.AttachmentServiceImpl;
import com.cretas.aims.service.impl.OssServiceImpl;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.net.URI;
import java.util.Date;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class OssBusinessAttachmentReadContractTest {
    private static final String FACTORY = "TEST-A";
    private static final String ROUTE = "/api/mobile/{factoryId}/attachments/A1/download-url";
    private static final String KEY = FACTORY + "/attachments/2026/11/24/file.pdf";
    private static final String MEDIA = "https://cretas-media-a.oss-cn-shanghai.aliyuncs.com";

    private final AttachmentRepository attachments = mock(AttachmentRepository.class);
    private final OSS sdk = mock(OSS.class);
    private final AttachmentPermissionResolver permissions = mock(AttachmentPermissionResolver.class);
    private final AttachmentRecordReadAccess recordAccess = mock(AttachmentRecordReadAccess.class);
    private final Attachment record = new Attachment();
    private MockMvc mvc;
    private AttachmentServiceImpl service;
    private OssConfig config;
    private OssServiceImpl oss;

    @BeforeEach
    void setup() {
        config = new OssConfig();
        config.setMediaBucket("cretas-media-a");
        config.setAudioBucket("cretas-audio-a");
        oss = new OssServiceImpl(sdk, config);
        service = new AttachmentServiceImpl(attachments, mock(ProductionReportRepository.class),
                mock(PurchaseOrderRepository.class), oss, config);
        record.setId("A1");
        record.setFactoryId(FACTORY);
        record.setEntityType(Attachment.EntityType.SHIPMENT);
        record.setEntityId("S1");
        record.setFileUrl(MEDIA + "/" + KEY);
        when(attachments.findByFactoryIdAndId(FACTORY, "A1")).thenReturn(Optional.of(record));
        var controller = new AttachmentController(service, permissions, attachments);
        org.springframework.test.util.ReflectionTestUtils.setField(controller, "attachmentRecordAccess", recordAccess);
        mvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    @Test
    void authorisedReadsMintFreshLinksAndKeepTheStoredValue() throws Exception {
        String original = record.getFileUrl();
        String first = MEDIA + "/" + KEY + "?sig=first";
        String second = MEDIA + "/" + KEY + "?sig=second";
        when(sdk.generatePresignedUrl(eq("cretas-media-a"), eq(KEY), any(Date.class)))
                .thenReturn(URI.create(first).toURL(), URI.create(second).toURL());

        mvc.perform(get(ROUTE, FACTORY))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.data.url").value(first));
        assertThat(record.getFileUrl()).isEqualTo(original);
        mvc.perform(get(ROUTE, FACTORY))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.url").value(second));

        assertThat(record.getFileUrl()).isEqualTo(original);
        verify(recordAccess, times(2)).require(FACTORY, record);
        verify(sdk, times(2)).generatePresignedUrl(eq("cretas-media-a"), eq(KEY), argThat(expiration ->
                expiration.getTime() > System.currentTimeMillis()
                        && expiration.getTime() <= System.currentTimeMillis() + 300_000L));
        verify(attachments, never()).save(any());
    }

    @Test
    void differentFactoryCannotReadRecord() throws Exception {
        mvc.perform(get(ROUTE, "TEST-B")).andExpect(status().isNotFound());
        verifyNoInteractions(sdk);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "PLATFORM_ADMIN,super_admin,200", "PLATFORM_ADMIN,platform_admin,200",
            "PLATFORM_ADMIN,developer,200", "PLATFORM_ADMIN,system_admin,403",
            "PLATFORM_ADMIN,auditor,403", "FACTORY_USER,operator,403"
    })
    void onlyFactoryBypassRolesCanSignForAnotherFactory(
            AuthenticatedActorType type, String role, int expectedStatus) throws Exception {
        var actor = new AuthenticatedActor(type, 42L, "TEST-B", role);
        when(sdk.generatePresignedUrl(eq("cretas-media-a"), eq(KEY), any(Date.class)))
                .thenReturn(URI.create(record.getFileUrl() + "?sig=authorized").toURL());

        mvc.perform(get(ROUTE, FACTORY).requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor))
                .andExpect(status().is(expectedStatus));
        if (expectedStatus == 200) {
            record.setFileUrl(MEDIA + "/TEST-B/attachments/2026/11/24/file.pdf");
            mvc.perform(get(ROUTE, FACTORY).requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor))
                    .andExpect(status().isNotFound());
            verify(sdk).generatePresignedUrl(eq("cretas-media-a"), eq(KEY), any(Date.class));
        } else {
            verifyNoInteractions(sdk);
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void purchaseReceiptUsesOrderScopeOrStandaloneReceiverScope(boolean linked) throws Exception {
        var purchases = mock(PurchaseService.class);
        var scopes = mock(DataScopeResolver.class);
        var receipt = new com.cretas.aims.entity.inventory.PurchaseReceiveRecord();
        receipt.setReceivedBy(42L);
        if (linked) {
            receipt.setPurchaseOrderId("PO1");
            var order = new com.cretas.aims.entity.inventory.PurchaseOrder();
            order.setCreatedBy(43L);
            when(purchases.getPurchaseOrderById(FACTORY, "PO1")).thenReturn(order);
        }
        when(purchases.getReceiveRecordById(FACTORY, "S1")).thenReturn(receipt);
        record.setEntityType(Attachment.EntityType.PURCHASE_RECEIPT);
        var resolver = new AttachmentRecordReadAccess(mock(CustomerService.class), mock(SalesService.class),
                mock(InvoiceService.class), mock(PaymentRecordService.class), mock(CustomerTrackingRecordRepository.class),
                scopes, purchases, mock(SalesOrderSuppliedMaterialRequirementRepository.class));
        var controller = new AttachmentController(service, permissions, attachments);
        org.springframework.test.util.ReflectionTestUtils.setField(controller, "attachmentRecordAccess", resolver);
        var route = MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(new GlobalExceptionHandler()).build();
        when(sdk.generatePresignedUrl(eq("cretas-media-a"), eq(KEY), any(Date.class)))
                .thenReturn(URI.create(record.getFileUrl() + "?sig=receipt").toURL());

        route.perform(get(ROUTE, FACTORY)).andExpect(status().isOk());
        long owner = linked ? 43L : 42L;
        verify(scopes).assertCanAccess(FACTORY, owner);
        doThrow(new BusinessException(403, "Denied")).when(scopes).assertCanAccess(FACTORY, owner);
        route.perform(get(ROUTE, FACTORY)).andExpect(status().isForbidden());

        record.setUploadedBy(42L);
        var uploader = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 42L, FACTORY, "warehouse_worker");
        route.perform(get(ROUTE, FACTORY).requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, uploader))
                .andExpect(status().isOk());
        var otherActor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 42L, "TEST-B", "warehouse_worker");
        route.perform(get(ROUTE, FACTORY).requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, otherActor))
                .andExpect(status().isForbidden());
        verify(sdk, times(2)).generatePresignedUrl(eq("cretas-media-a"), eq(KEY), any(Date.class));
    }

    @Test
    void recordPermissionIsRequiredBeforeSigning() throws Exception {
        doThrow(new BusinessException(403, "Denied")).when(permissions)
                .requireRead(any(), eq(Attachment.EntityType.SHIPMENT));
        mvc.perform(get(ROUTE, FACTORY)).andExpect(status().isForbidden());
        verifyNoInteractions(sdk);
    }

    @Test
    void parentRecordPermissionIsRequiredEvenWithModuleAccess() throws Exception {
        doThrow(new BusinessException(403, "Parent record access denied")).when(recordAccess).require(FACTORY, record);
        mvc.perform(get(ROUTE, FACTORY)).andExpect(status().isForbidden());
        verifyNoInteractions(sdk);
    }

    @Test
    void directShipmentWithoutOrderUsesTheCustomerRecordPermission() throws Exception {
        var sales = mock(SalesService.class);
        var customers = mock(CustomerService.class);
        var shipment = new com.cretas.aims.entity.inventory.SalesDeliveryRecord();
        shipment.setCustomerId("C1");
        when(sales.getDeliveryRecordById(FACTORY, "S1")).thenReturn(shipment);
        var users = mock(UserRepository.class);
        var user = mock(com.cretas.aims.entity.User.class);
        when(user.getRoleCode()).thenReturn("operator");
        when(user.getFactoryId()).thenReturn(FACTORY);
        when(users.findById(42L)).thenReturn(Optional.of(user));
        when(users.findByIdAndFactoryId(42L, FACTORY)).thenReturn(Optional.of(user));
        var rowScope = new DataScopeResolver(users, mock(RoleDefinitionRepository.class));
        var actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 42L, FACTORY, "operator");
        var requirements = mock(SalesOrderSuppliedMaterialRequirementRepository.class);
        var resolver = new AttachmentRecordReadAccess(customers, sales, mock(InvoiceService.class),
                mock(PaymentRecordService.class), mock(CustomerTrackingRecordRepository.class), rowScope,
                mock(PurchaseService.class), requirements);
        var controller = new AttachmentController(service, permissions, attachments);
        org.springframework.test.util.ReflectionTestUtils.setField(controller, "attachmentRecordAccess", resolver);
        var route = MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(new GlobalExceptionHandler()).build();
        String signed = MEDIA + "/" + KEY + "?sig=direct";
        when(sdk.generatePresignedUrl(eq("cretas-media-a"), eq(KEY), any(Date.class)))
                .thenReturn(URI.create(signed).toURL());

        when(customers.getCustomerById(FACTORY, "C1")).thenReturn(CustomerDTO.builder().createdBy(42L).build());
        route.perform(get(ROUTE, FACTORY).requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.url").value(signed));
        when(customers.getCustomerById(FACTORY, "C1")).thenReturn(CustomerDTO.builder().createdBy(43L).build());
        route.perform(get(ROUTE, FACTORY).requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor))
                .andExpect(status().isForbidden());
        verify(sales, never()).getSalesOrderById(any(), any());
        verify(sdk, times(1)).generatePresignedUrl(eq("cretas-media-a"), eq(KEY), any(Date.class));

        record.setEntityType(Attachment.EntityType.CUSTOMER_SUPPLIED_RECEIPT);
        var requirement = new com.cretas.aims.entity.inventory.SalesOrderSuppliedMaterialRequirement();
        requirement.setFactoryId(FACTORY);
        requirement.setSalesOrderId("SO1");
        when(requirements.findById("S1")).thenReturn(Optional.of(requirement));
        var order = mock(com.cretas.aims.entity.inventory.SalesOrder.class);
        when(sales.getSalesOrderById(FACTORY, "SO1")).thenReturn(order);
        when(order.getCreatedBy()).thenReturn(42L);
        route.perform(get(ROUTE, FACTORY).requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.url").value(signed));
        when(order.getCreatedBy()).thenReturn(43L);
        route.perform(get(ROUTE, FACTORY).requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor))
                .andExpect(status().isForbidden());
        record.setUploadedBy(42L);
        route.perform(get(ROUTE, FACTORY).requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor))
                .andExpect(status().isOk());
        requirement.setFactoryId("TEST-B");
        route.perform(get(ROUTE, FACTORY).requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor))
                .andExpect(status().isNotFound());
        verify(sdk, times(3)).generatePresignedUrl(eq("cretas-media-a"), eq(KEY), any(Date.class));
    }

    @Test
    void warehouseWriterCanIssueWastagePhotoUploadGrant() throws Exception {
        var users = mock(UserRepository.class);
        var user = new com.cretas.aims.entity.User();
        user.setId(42L);
        user.setFactoryId(FACTORY);
        when(users.findByIdAndFactoryId(42L, FACTORY)).thenReturn(Optional.of(user));
        var roles = mock(com.cretas.aims.service.PermissionService.class);
        when(roles.hasAnyPermission(user, "inventory:read_write", "warehouse:read_write")).thenReturn(true);
        var uploadService = mock(com.cretas.aims.service.attachment.AttachmentService.class);
        var controller = new AttachmentController(uploadService, new AttachmentPermissionResolver(roles, users), attachments);
        var route = MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(new GlobalExceptionHandler()).build();
        var request = post("/api/mobile/{factoryId}/attachments/upload-url", FACTORY).requestAttr("userId", 42L)
                .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE,
                        new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 42L, FACTORY, null))
                .contentType("application/json")
                .content("""
                        {"fileName":"proof.jpg","fileType":"image/jpeg","fileSize":100,"purpose":"WASTAGE"}
                        """);

        route.perform(request).andExpect(status().isOk());
        verify(uploadService).generateScopedUploadUrl(FACTORY, "proof.jpg", "image/jpeg",
                new AttachmentObjectScope(42L, null, null, AttachmentObjectScope.Purpose.WASTAGE));

        when(roles.hasAnyPermission(user, "inventory:read_write", "warehouse:read_write")).thenReturn(false);
        route.perform(request).andExpect(status().isForbidden());
        verifyNoMoreInteractions(uploadService);
    }

    @Test
    void persistedLegacyDisposalAndWastagePhotosSignOnlyTheirSameFactoryDatedObjects() throws Exception {
        var disposals = mock(com.cretas.aims.service.DisposalRecordService.class);
        var disposal = new com.cretas.aims.entity.DisposalRecord();
        var disposalController = new DisposalController(disposals);
        org.springframework.test.util.ReflectionTestUtils.setField(disposalController, "ossService", oss);
        when(disposals.getById(FACTORY, 7L)).thenReturn(Optional.of(disposal));
        var wastages = mock(com.cretas.aims.service.inventory.WastageReportService.class);
        var wastage = new com.cretas.aims.dto.inventory.WastageReportDTO();
        var wastageController = new WastageReportController(wastages);
        org.springframework.test.util.ReflectionTestUtils.setField(wastageController, "ossService", oss);
        org.springframework.test.util.ReflectionTestUtils.setField(wastageController, "objectMapper",
                new com.fasterxml.jackson.databind.ObjectMapper());
        when(wastages.getDetail("W1", FACTORY)).thenReturn(wastage);
        var route = MockMvcBuilders.standaloneSetup(disposalController, wastageController)
                .setControllerAdvice(new GlobalExceptionHandler()).build();
        String disposalRoute = "/api/mobile/{factoryId}/disposal-records/7/evidence/EVIDENCE/0/download-url";
        String wastageRoute = "/api/mobile/{factoryId}/wastage-reports/W1/photos/0/download-url";
        String key = FACTORY + "/attachments/2026/11/24/photo.jpg";
        String original = MEDIA + "/" + key;
        disposal.setEvidenceImages(original);
        wastage.setPhotoUrls("[\"" + original + "\"]");
        var signed = URI.create(original + "?sig=legacy").toURL();
        when(sdk.generatePresignedUrl(eq("cretas-media-a"), eq(key), any(Date.class))).thenReturn(signed);

        for (String endpoint : List.of(disposalRoute, wastageRoute)) {
            route.perform(get(endpoint, FACTORY).param("key", FACTORY + "/attachments/2026/11/24/ignored.jpg"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.url").value(signed.toString()));
        }
        assertThat(disposal.getEvidenceImages()).isEqualTo(original);
        assertThat(wastage.getPhotoUrls()).contains(original).doesNotContain("?sig");

        disposal.setEvidenceImages(original.replace(FACTORY, "TEST-B"));
        wastage.setPhotoUrls("[\"" + MEDIA + "/" + FACTORY + "/attachments/uploader/43/photo.jpg\"]");
        route.perform(get(disposalRoute, FACTORY)).andExpect(status().isNotFound());
        route.perform(get(wastageRoute, FACTORY)).andExpect(status().isNotFound());
        verify(sdk, times(2)).generatePresignedUrl(eq("cretas-media-a"), eq(key), any(Date.class));
        verifyNoMoreInteractions(sdk);
    }

    @Test
    void reportReadDecoratesPersistedLegacyYieldEvidenceWithoutChangingIt() throws Exception {
        String key = FACTORY + "/images/yield-evidence/2026/11/24/evidence.jpg";
        String stored = MEDIA + "/" + key;
        var row = new com.cretas.aims.dto.WorkReportResponse();
        row.setId(7L);
        row.setPhotos(List.of(stored, stored.replace(FACTORY, "TEST-B")));
        var preview = new com.cretas.aims.service.OssEvidencePreview(oss, config, attachments,
                mock(ProductionReportRepository.class), service);
        var signed = URI.create(stored + "?sig=yield").toURL();
        when(sdk.generatePresignedUrl(eq("cretas-media-a"), eq(key), any(Date.class))).thenReturn(signed);

        assertThat(preview.decorateReport(FACTORY, row).getPhotoDisplay().get(stored).url())
                .isEqualTo(signed.toString());
        assertThat(row.getPhotoDisplay().get(stored.replace(FACTORY, "TEST-B")).url()).isNull();
        assertThat(row.getPhotos()).containsExactly(stored, stored.replace(FACTORY, "TEST-B"));
        verify(sdk).generatePresignedUrl(eq("cretas-media-a"), eq(key), any(Date.class));
        verifyNoMoreInteractions(sdk);
    }

    @Test
    void newYieldEvidenceCanOnlyBeBoundByItsUploader() {
        for (String kind : List.of("images", "videos")) {
            String key = FACTORY + "/" + kind + "/yield-evidence/uploader/42/2026/11/24/example.png";
            AttachmentObjectScope.requireYieldEvidenceOwner(FACTORY, 42L, List.of(MEDIA + "/" + key), null);
            AttachmentObjectScope.requireYieldEvidenceOwner(FACTORY, 43L, List.of(key), List.of(key));
            org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                            AttachmentObjectScope.requireYieldEvidenceOwner(FACTORY, 43L, List.of(key), null))
                    .isInstanceOf(BusinessException.class)
                    .extracting(error -> ((BusinessException) error).getErrorCode()).isEqualTo("OSS_BINDING_DENIED");
        }
    }

    @Test
    void historicalObjectHasReadableErrorAndNeverReachesSdk() throws Exception {
        record.setFileUrl(record.getFileUrl().replace("cretas-media-a.", "cretas-media."));
        mvc.perform(get(ROUTE, FACTORY)).andExpect(status().isGone())
                .andExpect(jsonPath("$.message").value("历史附件暂时打不开"))
                .andExpect(jsonPath("$.errorCode").value("OSS_HISTORICAL_UNAVAILABLE"));
        verifyNoInteractions(sdk);
    }

    @Test
    void legacyBucketIsSignableOnceItIsTheConfiguredBucket() throws Exception {
        // 回到账号 B: 配置桶 = cretas-media, 旧链接要能签; 此时 A 桶链接不是配置桶也不是历史桶名 => 404 不签
        config.setMediaBucket("cretas-media");
        config.setAudioBucket("cretas-audio");
        String legacy = record.getFileUrl().replace("cretas-media-a.", "cretas-media.");
        record.setFileUrl(legacy);
        String signed = legacy + "?sig=b";
        when(sdk.generatePresignedUrl(eq("cretas-media"), eq(KEY), any(Date.class)))
                .thenReturn(URI.create(signed).toURL());
        mvc.perform(get(ROUTE, FACTORY)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.url").value(signed));
        verify(sdk).generatePresignedUrl(eq("cretas-media"), eq(KEY), any(Date.class));

        record.setFileUrl(MEDIA + "/" + KEY);
        mvc.perform(get(ROUTE, FACTORY)).andExpect(status().isNotFound());
        verifyNoMoreInteractions(sdk);
    }

    /**
     * 切回账号 B 后 (2026-11-28, oss-switch-to-b.sh): 库里 A 桶地址按脚本同一替换规则改成 B 桶地址,
     * 对象已补拷到 B。改写后的地址必须能按业务记录重新签名; 租户前缀、业务目录照旧把关,
     * 每次打开都重签 (过期链接靠再取一次恢复, 不缓存旧签名)。
     */
    @Test
    void migratedALinkSignsFromBAfterSwitchWithTenantAndDirectoryChecksKept() throws Exception {
        config.setMediaBucket("cretas-media");
        config.setAudioBucket("cretas-audio");
        String migrated = asSwitchScriptRewrites(record.getFileUrl());
        assertThat(migrated).isEqualTo("https://cretas-media.oss-cn-shanghai.aliyuncs.com/" + KEY);
        record.setFileUrl(migrated);
        String first = migrated + "?sig=b1";
        String second = migrated + "?sig=b2";
        when(sdk.generatePresignedUrl(eq("cretas-media"), eq(KEY), any(Date.class)))
                .thenReturn(URI.create(first).toURL(), URI.create(second).toURL());

        mvc.perform(get(ROUTE, FACTORY)).andExpect(status().isOk()).andExpect(jsonPath("$.data.url").value(first));
        mvc.perform(get(ROUTE, FACTORY)).andExpect(status().isOk()).andExpect(jsonPath("$.data.url").value(second));
        assertThat(record.getFileUrl()).isEqualTo(migrated);
        verify(sdk, times(2)).generatePresignedUrl(eq("cretas-media"), eq(KEY), argThat(expiration ->
                expiration.getTime() > System.currentTimeMillis()
                        && expiration.getTime() <= System.currentTimeMillis() + 300_000L));

        String bucketB = "https://cretas-media.oss-cn-shanghai.aliyuncs.com/";
        record.setFileUrl(bucketB + "TEST-B/attachments/2026/08/07/file.pdf");
        mvc.perform(get(ROUTE, FACTORY)).andExpect(status().isNotFound());
        record.setFileUrl(bucketB + FACTORY + "/files/invoices/2026/08/07/file.pdf");
        mvc.perform(get(ROUTE, FACTORY)).andExpect(status().isNotFound());
        mvc.perform(get(ROUTE, "TEST-B")).andExpect(status().isNotFound());
        verifyNoMoreInteractions(sdk);
    }

    @Test
    void historicalAndMigratedAudioSignFromTheBAudioBucketAfterSwitch() throws Exception {
        config.setMediaBucket("cretas-media");
        config.setAudioBucket("cretas-audio");
        String audioKey = FACTORY + "/voice-recognition/2026/11/20/call.mp3";
        String migrated = asSwitchScriptRewrites("https://cretas-audio-a.oss-cn-shanghai.aliyuncs.com/" + audioKey);
        assertThat(migrated).startsWith("https://cretas-audio.oss-cn-shanghai.aliyuncs.com/");
        when(sdk.generatePresignedUrl(eq("cretas-audio"), eq(audioKey), any(Date.class)))
                .thenReturn(URI.create(migrated + "?sig=a").toURL());

        assertThat(oss.signBusinessRead(FACTORY, migrated, "voice-recognition")).isEqualTo(migrated + "?sig=a");
        verify(sdk).generatePresignedUrl(eq("cretas-audio"), eq(audioKey), any(Date.class));

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> oss.signBusinessRead("TEST-B", migrated, "voice-recognition"))
                .isInstanceOf(BusinessException.class)
                .extracting(error -> ((BusinessException) error).getErrorCode()).isEqualTo("OSS_READ_NOT_FOUND");
        verifyNoMoreInteractions(sdk);
    }

    /** 与 /root/oss-switch-to-b.sh 第③步的 replace 规则一致。 */
    private static String asSwitchScriptRewrites(String stored) {
        return stored.replace("cretas-media-a.oss-", "cretas-media.oss-").replace("cretas-audio-a.oss-", "cretas-audio.oss-");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "en-US,This historical attachment is temporarily unavailable.",
            "it-IT,L’allegato storico è temporaneamente non disponibile."
    })
    void historicalObjectUsesRequestLanguage(String locale, String expected) throws Exception {
        record.setFileUrl(record.getFileUrl().replace("cretas-media-a.", "cretas-media."));
        try (var ignored = RequestLocaleContext.bind(locale)) {
            mvc.perform(get(ROUTE, FACTORY)).andExpect(status().isGone())
                    .andExpect(jsonPath("$.message").value(expected));
        }
        verifyNoInteractions(sdk);
    }

    @Test
    void signerFailureDoesNotReturnTheStoredUrl() throws Exception {
        when(sdk.generatePresignedUrl(anyString(), anyString(), any(Date.class)))
                .thenThrow(new IllegalStateException("SDK read signing unavailable"));
        mvc.perform(get(ROUTE, FACTORY)).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.errorCode").value("OSS_READ_UNAVAILABLE"))
                .andExpect(jsonPath("$.data.url").doesNotExist());
    }

    @Test
    void crossFactoryObjectAndDifferentBusinessDirectoryCannotBeSigned() throws Exception {
        record.setFileUrl(MEDIA + "/TEST-B/attachments/2026/11/24/file.pdf");
        mvc.perform(get(ROUTE, FACTORY)).andExpect(status().isNotFound());
        record.setFileUrl(MEDIA + "/" + FACTORY + "/files/invoices/2026/11/24/file.pdf");
        mvc.perform(get(ROUTE, FACTORY)).andExpect(status().isNotFound());
        verifyNoInteractions(sdk);
    }

    @Test
    void uploadGrantCanOnlyBeRegisteredByItsUploaderOrForItsBoundRecord() throws Exception {
        String path = "/api/mobile/{factoryId}/attachments";
        String original = MEDIA + "/" + FACTORY + "/attachments/uploader/42/2026/11/24/file.pdf";
        var user = new com.cretas.aims.entity.User();
        when(permissions.resolveCurrentUser(any())).thenReturn(user);
        when(attachments.save(any(Attachment.class))).thenAnswer(invocation -> invocation.getArgument(0));
        String payload = """
                {"fileCategory":"DOCUMENT","entityType":"RD_SAMPLE","entityId":"SAMPLE-1",
                 "fileName":"file.pdf","fileUrl":"%s","fileSize":100,"fileType":"application/pdf"}
                """;

        user.setId(42L);
        mvc.perform(post(path, FACTORY).contentType("application/json").content(payload.formatted(original)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.fileUrl").value(original));
        user.setId(43L);
        mvc.perform(post(path, FACTORY).contentType("application/json").content(payload.formatted(original)))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.errorCode").value("OSS_BINDING_DENIED"));
        user.setId(42L);
        mvc.perform(post(path, FACTORY).contentType("application/json").content(payload.formatted(MEDIA + "/" + KEY)))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.errorCode").value("OSS_BINDING_DENIED"));
        verify(attachments, times(1)).save(any(Attachment.class));
    }
}
