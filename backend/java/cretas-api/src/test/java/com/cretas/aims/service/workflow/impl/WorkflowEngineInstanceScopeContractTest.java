package com.cretas.aims.service.workflow.impl;

import com.cretas.aims.entity.workflow.ApprovalWorkflowInstance;
import com.cretas.aims.repository.workflow.ApprovalWorkflowInstanceRepository;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class WorkflowEngineInstanceScopeContractTest {
    private final ApprovalWorkflowInstanceRepository instances = mock(ApprovalWorkflowInstanceRepository.class);
    private final WorkflowEngineServiceImpl engine = new WorkflowEngineServiceImpl(instances, null, null, null, null);

    @Test
    void pinnedTransitionRejectsNullInstanceIdBeforeLookup() {
        org.assertj.core.api.Assertions.assertThatNullPointerException()
                .isThrownBy(() -> engine.transitionNodeForFactory("A", null, 1L, "finance_manager",
                        com.cretas.aims.entity.workflow.ApprovalHistory.HistoryAction.APPROVE, null, "a1"))
                .withMessage("instanceId must not be null");
        org.mockito.Mockito.verifyNoInteractions(instances);
    }

    @Test
    void foreignAndMissingIdsAreEmptyWithinTheCallersFactory() {
        ApprovalWorkflowInstance foreign = ApprovalWorkflowInstance.builder().factoryId("B").id("other").build();
        when(instances.findByFactoryIdAndIdIn("B", List.of("other"))).thenReturn(List.of(foreign));

        assertThat(engine.getInstance("A", "other")).isEmpty();
        assertThat(engine.getInstance("A", "missing")).isEmpty();
        verify(instances).findByFactoryIdAndIdIn("A", List.of("other"));
        verify(instances).findByFactoryIdAndIdIn("A", List.of("missing"));
        verify(instances, never()).findById(any());
        assertThat(engine.getInstance("B", "other")).containsSame(foreign);
    }

    @Test
    void rejectsAForeignRowEvenIfTheRepositoryReturnsIt() {
        ApprovalWorkflowInstance foreign = ApprovalWorkflowInstance.builder().factoryId("B").id("other").build();
        when(instances.findByFactoryIdAndIdIn("A", List.of("other"))).thenReturn(List.of(foreign));

        assertThat(engine.getInstance("A", "other")).isEmpty();
        verify(instances, never()).findById(any());
    }
}
