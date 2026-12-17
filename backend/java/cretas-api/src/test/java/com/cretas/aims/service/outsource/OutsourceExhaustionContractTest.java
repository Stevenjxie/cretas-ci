package com.cretas.aims.service.outsource;

import com.cretas.aims.entity.MaterialBatch;
import com.cretas.aims.entity.enums.MaterialBatchStatus;
import com.cretas.aims.repository.MaterialBatchRepository;
import com.cretas.aims.service.gate.MaterialBatchStateGate;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;

class OutsourceExhaustionContractTest {
    @Test
    void exhaustedAvailableBecomesDepletedAndHeldStatusIsPreservedIfGateWasPassedEarlier() {
        MaterialBatchRepository repo = mock(MaterialBatchRepository.class);
        OutsourceService service = mock(OutsourceService.class, CALLS_REAL_METHODS);
        ReflectionTestUtils.setField(service, "materialBatchRepository", repo);
        MaterialBatch normal = batch(MaterialBatchStatus.AVAILABLE);
        ReflectionTestUtils.invokeMethod(service, "consumeOutsourceBatch", normal, BigDecimal.ONE);
        assertEquals(MaterialBatchStatus.DEPLETED, normal.getStatus());
        verify(repo).save(normal);

        // Simulate a status transition after admission to exercise the defensive exhaustion rule.
        MaterialBatch held = batch(MaterialBatchStatus.INSPECTING);
        try (MockedStatic<MaterialBatchStateGate> gate = mockStatic(MaterialBatchStateGate.class)) {
            ReflectionTestUtils.invokeMethod(service, "consumeOutsourceBatch", held, BigDecimal.ONE);
            gate.verify(() -> MaterialBatchStateGate.assertUsable(held));
        }
        assertEquals(MaterialBatchStatus.INSPECTING, held.getStatus());
        verify(repo).save(held);
    }

    private MaterialBatch batch(MaterialBatchStatus status) {
        MaterialBatch b = new MaterialBatch();
        b.setStatus(status); b.setReceiptQuantity(BigDecimal.ONE);
        b.setUsedQuantity(BigDecimal.ZERO); b.setReservedQuantity(BigDecimal.ZERO);
        return b;
    }
}
