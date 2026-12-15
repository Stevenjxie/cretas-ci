package com.cretas.aims.ai.tool.impl.workflow;

import com.cretas.aims.entity.workflow.ApprovalWorkflowInstance;
import com.cretas.aims.service.workflow.WorkflowEngineService;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Collections;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ApprovalPendingQueryPresentationContractTest {
    @ParameterizedTest
    @CsvSource({"35,1,20,5,30", "22,2,2,2,20", "5,1,5,5,0"})
    void countsAllPendingItemsOutsideThePreview(int total, int page, int returned, int shown, int omitted)
            throws Exception {
        var tool = new ApprovalPendingQueryTool();
        var engine = mock(WorkflowEngineService.class);
        ReflectionTestUtils.setField(tool, "workflowEngine", engine);
        var item = new ApprovalWorkflowInstance();
        item.setModuleCode("SALES_ORDER");
        item.setBusinessEntityId("SO-1");
        var request = PageRequest.of(page - 1, 20);
        when(engine.findPendingForRole("F006", "manager", null, request))
                .thenReturn(new PageImpl<>(Collections.nCopies(returned, item), request, total));

        var result = tool.doExecute("F006", Map.of("page", page, "size", 20),
                Map.of("userRole", "manager", "userId", 42L));
        String message = result.get("message").toString();
        assertTrue(message.contains("当前有 " + total + " 项待审批"), message);
        assertEquals(shown, message.lines().filter(line -> line.contains("销售订单 SO-1")).count(), message);
        if (omitted == 0) {
            assertFalse(message.contains("未列出"), message);
        } else {
            assertTrue(message.contains("另有 " + omitted + " 项未列出"), message);
        }
    }
}
