import { flushPromises, shallowMount } from '@vue/test-utils';
import { nextTick } from 'vue';
import { describe, expect, it, vi } from 'vitest';

const routerHarness = vi.hoisted(() => ({
  route: null as any,
  push: vi.fn().mockResolvedValue(undefined),
}));
const canvasHarness = vi.hoisted(() => ({ state: null as any }));

vi.mock('vue-router', async () => {
  const { reactive } = await import('vue');
  routerHarness.route = reactive({
    query: { tab: 'approval', decisionType: 'SALES_ORDER_APPROVAL' } as Record<string, string | undefined>,
  });
  return {
    useRoute: () => routerHarness.route,
    useRouter: () => ({ push: routerHarness.push }),
  };
});

vi.mock('../composables/useCanvasEditor', async () => {
  const { ref } = await import('vue');
  canvasHarness.state = {
    factoryId: ref('F006'),
    selectedModule: ref(''),
    activeTab: ref('workflow'),
    dirtyCount: ref(0),
    leftCollapsed: ref(false),
    rightCollapsed: ref(false),
    isOnboarding: ref(false),
    inFlightAction: ref(null),
    toggleLeft: vi.fn(),
    toggleRight: vi.fn(),
    enterFocusMode: vi.fn(),
    exitFocusMode: vi.fn(),
    loadVersion: vi.fn().mockResolvedValue(undefined),
    applyResponsive: vi.fn(),
    clearDirty: vi.fn(),
  };
  return { useCanvasEditor: () => canvasHarness.state };
});

vi.mock('@/store/modules/auth', () => ({ useAuthStore: () => ({ factoryId: 'F006' }) }));
vi.mock('@/api/approvalWorkflow', async (importOriginal) => ({
  ...await importOriginal<typeof import('@/api/approvalWorkflow')>(),
  getDecisionTypes: async () => ({ success: true, data: ['SHORTAGE_DECISION'] }),
  getDecisionTypesMetadata: async () => ({ success: true, data: [] }),
  getWorkflowsByDecisionType: async () => ({ success: true, data: [] }),
  getApprovalDirectory: async () => ({ roles: [], users: [] }),
}));

import { buildApprovalCatalog, buildOaCanvasQuery } from '@/views/system/approval-chains/approvalCatalog';
import ApprovalWorkflowEditor from '../../approval-workflow-editor/index.vue';
import StepListEditor from '../../approval-workflow-editor/components/StepListEditor.vue';
import CanvasEditor from '../index.vue';

describe('Canvas editor route query synchronization', () => {
  it('reacts to approval deep links and browser-style query changes without remounting', async () => {
    const wrapper = shallowMount(CanvasEditor);
    await flushPromises();

    expect(canvasHarness.state.activeTab.value).toBe('approval');
    expect(canvasHarness.state.isOnboarding.value).toBe(false);

    routerHarness.route.query.tab = 'workflow';
    delete routerHarness.route.query.decisionType;
    await nextTick();
    expect(canvasHarness.state.activeTab.value).toBe('workflow');

    routerHarness.route.query.tab = 'approval';
    routerHarness.route.query.decisionType = 'SALES_ORDER_APPROVAL';
    await nextTick();
    expect(canvasHarness.state.activeTab.value).toBe('approval');

    wrapper.unmount();
  });

  it('opens the shortage chain in step mode and generates a single blocking approval', async () => {
    const [item] = buildApprovalCatalog([{
      decisionType: 'SHORTAGE_DECISION', chineseName: '缺料决定', description: '',
      category: 'QUALITY_MATERIAL', defaultApproverRoles: [], moduleCode: 'SHORTAGE_DECISION', wired: true,
    }], [], []);
    routerHarness.route.query = buildOaCanvasQuery(item);
    const wrapper = shallowMount(CanvasEditor, {
      global: { stubs: { ApprovalWorkflowEditor: false, StepListEditor: false } },
    });
    await flushPromises();
    const editor = wrapper.getComponent(ApprovalWorkflowEditor);
    expect(editor.props()).toMatchObject({ initialDecisionType: 'SHORTAGE_DECISION', lockDecisionType: true });
    const vm = (editor.vm as any).$.setupState;
    await vm.enableApprovalDraft();
    await flushPromises();
    const list = editor.getComponent(StepListEditor);
    expect(list.props('singleSigner')).toBe(true);
    const controls = (list.vm as any).$.setupState;
    controls.addStep('approval');
    await nextTick();
    expect(list.props('steps')[0].emptyAction).toBe('block');
    expect(vm.canSave).toBe(false);
    controls.patchApprover(0, { userIds: ['42', '43'] });
    expect(vm.canSave).toBe(false);
    await nextTick();
    controls.updateUsers(0, '42');
    await nextTick();
    controls.addStep('cc');
    controls.addStep('approval');
    await nextTick();
    expect(vm.canSave).toBe(true);
    expect(vm.serializeStepFlow()).toMatchObject({
      decisionType: 'SHORTAGE_DECISION',
      nodes: [
        { type: 'start' },
        { type: 'approval', config: { approverUserIds: ['42'], approverRoles: [], requiredApprovers: 1, approvalMode: 'or', emptyAction: 'block' } },
        { type: 'end' }, { type: 'end' },
      ],
    });
    wrapper.unmount();
  });
});
