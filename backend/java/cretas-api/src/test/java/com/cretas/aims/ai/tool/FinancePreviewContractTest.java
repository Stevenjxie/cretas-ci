package com.cretas.aims.ai.tool;

import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.impl.finance.InvoiceApproveTool;
import com.cretas.aims.ai.tool.impl.finance.PaymentRecordTool;
import com.cretas.aims.entity.enums.InvoiceStatus;
import com.cretas.aims.entity.finance.InvoiceRecord;
import com.cretas.aims.repository.inventory.SalesOrderRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.service.finance.InvoiceService;
import com.cretas.aims.service.finance.PaymentRecordService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class FinancePreviewContractTest {
    @Mock PaymentRecordService payments;
    @Mock InvoiceService invoices;
    @Mock SalesOrderRepository orders;
    @InjectMocks PaymentRecordTool payment;
    @InjectMocks InvoiceApproveTool invoice;
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void paymentSupportsPreview() {
        assertThat(payment.supportsPreview()).isTrue();
    }

    @Test
    void invoiceSupportsPreview() {
        assertThat(invoice.supportsPreview()).isTrue();
    }

    @Test
    void separatesFreeTextFromBankReferences() {
        JsonNode fields = mapper.valueToTree(payment.getParametersSchema()).path("properties");
        assertThat(fields.path("remark").path("description").asText()).contains("备注", "说明", "备注 QA-x");
        assertThat(fields.path("paymentReference").path("description").asText()).contains("银行流水号", "交易", "备注");
    }

    private JsonNode preview(AbstractBusinessTool tool, Map<String, Object> parameters, String factory) throws Exception {
        ReflectionTestUtils.setField(tool, "objectMapper", mapper);
        var actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 42L, factory, "finance_manager");
        try (var ignored = AuthenticatedActor.trustedAsyncScope(actor)) {
            return mapper.readTree(tool.preview(ToolCall.of("p", tool.getToolName(), mapper.writeValueAsString(parameters)),
                    Map.of("factoryId", "F006", "userId", 42L, "userRole", "finance_manager")));
        }
    }

    @Test
    void forgedParametersCannotReplaceTheFactoryActor() throws Exception {
        var forged = Map.<String, Object>of("factoryId", "F006", "userId", 42L,
                "salesOrderId", "so", "amount", 10, "invoiceId", "inv");
        for (var tool : java.util.List.of(payment, invoice)) {
            assertThat(preview(tool, forged, "OTHER").path("errorCode").asInt()).isEqualTo(403);
        }
        verifyNoInteractions(payments, invoices, orders);
    }

    @Test
    void refusesAlreadyApprovedWithoutWriting() throws Exception {
        var record = new InvoiceRecord();
        record.setStatus(InvoiceStatus.APPROVED);
        when(invoices.getInvoice("F006", "inv")).thenReturn(record);
        var result = preview(invoice, Map.of("invoiceId", "inv", "factoryId", "OTHER", "userId", 999), "F006");
        assertThat(result.path("error").asText()).contains("REQUESTED", "APPROVED");
        verify(invoices).getInvoice("F006", "inv");
        verifyNoMoreInteractions(invoices);
        verifyNoInteractions(orders);
    }
}
