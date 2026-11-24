package com.cretas.aims.controller.finance;

import com.cretas.aims.annotation.RequirePermission;
import com.cretas.aims.entity.enums.InvoiceStatus;
import com.cretas.aims.entity.finance.InvoiceRecord;
import com.cretas.aims.entity.inventory.SalesOrder;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.InvoiceRecordRepository;
import com.cretas.aims.repository.inventory.SalesOrderRepository;
import com.cretas.aims.security.DataScopeResolver;
import com.cretas.aims.service.OssService;
import com.cretas.aims.service.finance.InvoiceService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import java.util.Optional;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class InvoiceDownloadUrlContractTest {
    final InvoiceService invoices = mock(InvoiceService.class);
    final SalesOrderRepository orders = mock(SalesOrderRepository.class);
    final OssService oss = mock(OssService.class);
    final DataScopeResolver scope = mock(DataScopeResolver.class);
    final InvoiceController controller = new InvoiceController(invoices, mock(InvoiceRecordRepository.class), scope, oss, orders);
    InvoiceRecord invoice;
    SalesOrder order;
    @BeforeEach void setup() {
        invoice = new InvoiceRecord(); invoice.setFactoryId("TEST-A"); invoice.setSalesOrderId("SO-1");
        invoice.setStatus(InvoiceStatus.ISSUED); invoice.setInvoicePdfUrl("https://example.invalid/stored.pdf");
        order = new SalesOrder(); order.setFactoryId("TEST-A"); order.setCreatedBy(7L);
        when(invoices.getInvoice("TEST-A", "INV-1")).thenReturn(invoice);
        when(orders.findById("SO-1")).thenReturn(Optional.of(order));
    }
    @Test void signsStoredPdfAfterSourceOrderAuthorizationAndDisablesCaching() throws Exception {
        when(oss.signBusinessRead("TEST-A", invoice.getInvoicePdfUrl(), "files/invoices", "images/invoices"))
                .thenReturn("https://example.invalid/fresh.pdf");
        var response = controller.downloadUrl("TEST-A", "INV-1");
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(response.getHeaders().getCacheControl()).isEqualTo("no-store");
        assertThat(response.getBody()).isEqualTo(java.util.Map.of("success", true, "data", java.util.Map.of("url", "https://example.invalid/fresh.pdf")));
        var sequence = inOrder(scope, oss);
        sequence.verify(scope).assertCanAccess("TEST-A", 7L);
        sequence.verify(oss).signBusinessRead("TEST-A", invoice.getInvoicePdfUrl(), "files/invoices", "images/invoices");
        assertThat(InvoiceController.class.getMethod("downloadUrl", String.class, String.class)
                .getAnnotation(RequirePermission.class).value()).containsExactly("finance:read_write", "finance:read", "sales:read_write", "sales:read");
    }
    @Test void imagePreviouslyUploadedForInvoiceCanBeDownloaded() throws Exception {
        String key = "TEST-A/images/invoices/2026/11/24/scan.jpg";
        invoice.setInvoicePdfUrl("https://cretas-media-a.oss-cn-shanghai.aliyuncs.com/" + key);
        var sdk = mock(com.aliyun.oss.OSS.class);
        var config = new com.cretas.aims.config.OssConfig();
        config.setMediaBucket("cretas-media-a");
        var signer = new com.cretas.aims.service.impl.OssServiceImpl(sdk, config);
        var realController = new InvoiceController(invoices, mock(InvoiceRecordRepository.class), scope, signer, orders);
        var signed = java.net.URI.create(invoice.getInvoicePdfUrl() + "?test-signature=fresh").toURL();
        when(sdk.generatePresignedUrl(eq("cretas-media-a"), eq(key), any(java.util.Date.class))).thenReturn(signed);

        assertThat(realController.downloadUrl("TEST-A", "INV-1").getBody())
                .isEqualTo(java.util.Map.of("success", true, "data", java.util.Map.of("url", signed.toString())));
        verify(scope).assertCanAccess("TEST-A", 7L);
    }
    @Test void rejectsInvoiceOutsideFactoryBeforeSigning() {
        when(invoices.getInvoice("TEST-A", "INV-1")).thenThrow(new IllegalArgumentException("not found"));
        assertThatThrownBy(() -> controller.downloadUrl("TEST-A", "INV-1")).isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(oss, scope); verify(orders, never()).findById(any());
    }
    @Test void rejectsAnotherCreatorsInvoiceBeforeSigning() {
        doThrow(new BusinessException(403, "out of scope")).when(scope).assertCanAccess("TEST-A", 7L);
        assertThatThrownBy(() -> controller.downloadUrl("TEST-A", "INV-1")).isInstanceOf(BusinessException.class).hasMessageContaining("out of scope");
        verifyNoInteractions(oss);
    }
    @Test void rejectsOrderFromAnotherFactoryBeforeSigning() {
        order.setFactoryId("TEST-B");
        assertThatThrownBy(() -> controller.downloadUrl("TEST-A", "INV-1")).isInstanceOf(BusinessException.class).hasMessageContaining("关联订单");
        verifyNoInteractions(oss, scope);
    }
    @Test void rejectsMissingSourceOrderBeforeSigning() {
        when(orders.findById("SO-1")).thenReturn(Optional.empty());
        assertThatThrownBy(() -> controller.downloadUrl("TEST-A", "INV-1")).isInstanceOf(BusinessException.class);
        invoice.setSalesOrderId(null);
        assertThatThrownBy(() -> controller.downloadUrl("TEST-A", "INV-1")).isInstanceOf(BusinessException.class);
        verifyNoInteractions(oss, scope);
    }
    @ParameterizedTest @EnumSource(value=InvoiceStatus.class, names="ISSUED", mode=EnumSource.Mode.EXCLUDE)
    void rejectsUnissuedInvoiceEvenWithStoredUrl(InvoiceStatus status) {
        invoice.setStatus(status);
        assertThatThrownBy(() -> controller.downloadUrl("TEST-A", "INV-1")).isInstanceOf(BusinessException.class).hasMessageContaining("尚未出具")
                .satisfies(error -> assertThat(((BusinessException) error).getActionHint()).contains("开票记录"));
        verifyNoInteractions(oss);
    }
    @Test void rejectsMissingPdfAndSigningFailure() {
        invoice.setInvoicePdfUrl(null);
        assertThatThrownBy(() -> controller.downloadUrl("TEST-A", "INV-1")).isInstanceOf(BusinessException.class);
        invoice.setInvoicePdfUrl(" ");
        assertThatThrownBy(() -> controller.downloadUrl("TEST-A", "INV-1")).isInstanceOf(BusinessException.class);
        verifyNoInteractions(oss);
        invoice.setInvoicePdfUrl("https://example.invalid/stored.pdf");
        when(oss.signBusinessRead("TEST-A", invoice.getInvoicePdfUrl(), "files/invoices", "images/invoices"))
                .thenThrow(new BusinessException(503, "附件暂时打不开").withCode("OSS_READ_UNAVAILABLE"));
        assertThatThrownBy(() -> controller.downloadUrl("TEST-A", "INV-1"))
                .isInstanceOfSatisfying(BusinessException.class, error -> {
                    assertThat(error.getCode()).isEqualTo(503);
                    assertThat(error.getErrorCode()).isEqualTo("OSS_READ_UNAVAILABLE");
                });
    }
}
