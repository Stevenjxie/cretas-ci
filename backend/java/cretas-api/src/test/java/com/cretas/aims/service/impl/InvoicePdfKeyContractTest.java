package com.cretas.aims.service.impl;

import com.aliyun.oss.OSS;
import com.cretas.aims.config.OssConfig;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class InvoicePdfKeyContractTest {
    @Test
    void retryReusesKeyButCannotOverwriteAnotherAttachment() {
        OssConfig config = mock(OssConfig.class);
        when(config.getMediaBucket()).thenReturn("media");
        when(config.getMediaUrlPrefix()).thenReturn("https://media.invalid");
        OssServiceImpl service = new OssServiceImpl(mock(OSS.class), config);
        var pdf = new MockMultipartFile("pdf", "first.pdf", "application/pdf", new byte[]{1});
        var retry = new MockMultipartFile("pdf", "copy.pdf", "application/pdf", new byte[]{1});
        var different = new MockMultipartFile("pdf", "first.pdf", "application/pdf", new byte[]{2});
        String url = service.uploadInvoicePdf(pdf, "F1", "I1");
        assertThat(url).startsWith("https://media.invalid/F1/files/invoices/").endsWith(".pdf")
                .isEqualTo(service.uploadInvoicePdf(retry, "F1", "I1"))
                .isNotEqualTo(service.uploadInvoicePdf(different, "F1", "I1"))
                .isNotEqualTo(service.uploadInvoicePdf(pdf, "F2", "I1"))
                .isNotEqualTo(service.uploadInvoicePdf(pdf, "F1", "I2"));
    }
}
