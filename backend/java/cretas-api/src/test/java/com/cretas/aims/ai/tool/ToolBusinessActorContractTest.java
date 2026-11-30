package com.cretas.aims.ai.tool;

import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.impl.finance.InvoiceApproveTool;
import com.cretas.aims.ai.tool.impl.finance.PaymentRecordTool;
import com.cretas.aims.ai.tool.impl.rd.SampleApproveTool;
import com.cretas.aims.entity.enums.InvoiceStatus;
import com.cretas.aims.entity.enums.PaymentMethod;
import com.cretas.aims.entity.enums.PaymentRecordStatus;
import com.cretas.aims.entity.finance.InvoiceRecord;
import com.cretas.aims.entity.finance.PaymentRecord;
import com.cretas.aims.entity.rd.ProductSample;
import com.cretas.aims.i18n.ErrorMessages;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.service.finance.InvoiceService;
import com.cretas.aims.service.finance.PaymentRecordService;
import com.cretas.aims.service.rd.ProductSampleService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ToolBusinessActorContractTest {
    private static final String FACTORY = "F006";
    private static final long EMPLOYEE = 42L;
    private static final Map<String, Object> INVOICE = Map.of("invoiceId", "QA-invoice");
    private static final Map<String, Object> PAYMENT = Map.of("salesOrderId", "QA-order", "amount", 20);
    private static final Map<String, Object> SAMPLE = Map.of("sampleId", "QA-sample", "action", "approve");
    private static final Map<String, Object> REJECTION = Map.of("sampleId", "QA-sample", "action", "reject");

    @Mock private InvoiceService invoiceService;
    @Mock private PaymentRecordService paymentRecordService;
    @Mock private ProductSampleService sampleService;
    @InjectMocks private InvoiceApproveTool invoiceTool;
    @InjectMocks private PaymentRecordTool paymentTool;
    @InjectMocks private SampleApproveTool sampleTool;
    private final ObjectMapper mapper = new ObjectMapper();

    @BeforeEach
    void configureToolJson() {
        ReflectionTestUtils.setField(invoiceTool, "objectMapper", mapper);
        ReflectionTestUtils.setField(paymentTool, "objectMapper", mapper);
        ReflectionTestUtils.setField(sampleTool, "objectMapper", mapper);
    }

    @Test
    void usesTheAuthenticatedEmployeeForEachBusinessOperation() throws Exception {
        InvoiceRecord invoice = new InvoiceRecord();
        invoice.setInvoiceNumber("QA-invoice");
        invoice.setStatus(InvoiceStatus.APPROVED);
        PaymentRecord payment = new PaymentRecord();
        payment.setPaymentNumber("QA-payment");
        payment.setAmount(BigDecimal.valueOf(20));
        payment.setStatus(PaymentRecordStatus.PENDING);
        ProductSample sample = new ProductSample();
        sample.setSampleCode("QA-sample");
        sample.setStatus("APPROVED");

        when(invoiceService.approveInvoice(FACTORY, "QA-invoice", EMPLOYEE, null)).thenReturn(invoice);
        when(paymentRecordService.recordPayment(FACTORY, "QA-order", BigDecimal.valueOf(20),
                PaymentMethod.BANK_TRANSFER, null, null, null, EMPLOYEE, null)).thenReturn(payment);
        when(sampleService.approveSample(FACTORY, "QA-sample", EMPLOYEE, null)).thenReturn(sample);

        var actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, EMPLOYEE, FACTORY, "factory_super_admin");
        try (var scope = AuthenticatedActor.trustedAsyncScope(actor)) {
            assertThat(run(invoiceTool, Map.of("invoiceId", "QA-invoice", "userId", "untrusted-model-value"))
                    .path("success").asBoolean()).isTrue();
            assertThat(run(paymentTool, PAYMENT).path("success").asBoolean()).isTrue();
            assertThat(run(sampleTool, SAMPLE).path("success").asBoolean()).isTrue();
        }
    }

    @Test
    void doesNotStartWritesWithoutAnAuthenticatedFactoryActor() throws Exception {
        assertDenied(invoiceTool, INVOICE);
        assertDenied(paymentTool, PAYMENT);
        assertDenied(sampleTool, REJECTION);
        verifyNoInteractions(invoiceService, paymentRecordService, sampleService);
    }

    @Test
    void refusesAnActorFromAnotherFactory() throws Exception {
        var actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, EMPLOYEE, "QA-other", "finance_manager");
        try (var scope = AuthenticatedActor.trustedAsyncScope(actor)) {
            assertDenied(invoiceTool, INVOICE);
            assertDenied(paymentTool, PAYMENT);
            assertDenied(sampleTool, SAMPLE);
        }
        verifyNoInteractions(invoiceService, paymentRecordService, sampleService);
    }

    @Test
    void refusesPlatformActorsForFactoryEmployeeOperations() throws Exception {
        var actor = new AuthenticatedActor(AuthenticatedActorType.PLATFORM_ADMIN, EMPLOYEE, null, "super_admin");
        try (var scope = AuthenticatedActor.trustedAsyncScope(actor)) {
            assertDenied(invoiceTool, INVOICE);
            assertDenied(paymentTool, PAYMENT);
            assertDenied(sampleTool, SAMPLE);
        }
        verifyNoInteractions(invoiceService, paymentRecordService, sampleService);
    }

    private void assertDenied(AbstractBusinessTool tool, Map<String, Object> arguments) throws Exception {
        JsonNode result = run(tool, arguments);
        assertThat(result.path("errorCode").asInt()).isEqualTo(403);
        assertThat(result.path("error").asText()).isEqualTo(ErrorMessages.text("tool.factoryActorRequired"));
    }

    private JsonNode run(AbstractBusinessTool tool, Map<String, Object> arguments) throws Exception {
        return mapper.readTree(tool.execute(
                ToolCall.of("qa", tool.getToolName(), mapper.writeValueAsString(arguments)),
                Map.of("factoryId", FACTORY, "userId", EMPLOYEE)));
    }
}
