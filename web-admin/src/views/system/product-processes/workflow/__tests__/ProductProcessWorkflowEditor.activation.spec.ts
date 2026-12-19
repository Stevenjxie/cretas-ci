import { flushPromises, mount, shallowMount } from '@vue/test-utils';
import { ElAlert, ElMessage, ElMessageBox } from 'element-plus';
import { defineComponent, nextTick, type VNode } from 'vue';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { i18n, loadLocaleModule } from '@/i18n';
import { setExplicitLocale } from '@/i18n/preferences';
import { pseudoLocale, pseudoMessage } from '@/i18n/pseudoLocale';
import ProductProcessWorkflowEditor from '../ProductProcessWorkflowEditor.vue';
import { reconcileWorkflowUnits } from '../workflowUnits';
import WorkflowMaterialNode from '../WorkflowMaterialNode.vue';
import type {
  ProductProcessWorkflowActivation,
  ProductProcessWorkflowDefinition,
  WorkflowBomSyncClassification,
  WorkflowBomSyncIssue,
  WorkflowBomSyncPreflight,
} from '../types';

await loadLocaleModule('production');

const apiMocks = vi.hoisted(() => ({
  get: vi.fn(),
  post: vi.fn(),
  createWorkProcess: vi.fn(),
  getActiveWorkProcesses: vi.fn(),
  getWorkProcessCategories: vi.fn(),
  getProductWorkProcesses: vi.fn(),
  updateWorkProcess: vi.fn(),
  getProductProcessWorkflow: vi.fn(),
  getProductProcessWorkflowActivation: vi.fn(),
  getWorkflowBomSyncPreflight: vi.fn(),
  getProductConfigurationReadiness: vi.fn(),
  checkProductProcessWorkflowCompleteness: vi.fn(),
  publishAndActivateProductProcessWorkflow: vi.fn(),
  saveProductProcessWorkflowDraft: vi.fn(),
  activateProductProcessWorkflow: vi.fn(),
  deactivateProductProcessWorkflow: vi.fn(),
}));

vi.mock('@/api/request', () => ({ get: apiMocks.get, post: apiMocks.post }));
vi.mock('@/api/processProduction', () => ({
  createWorkProcess: apiMocks.createWorkProcess,
  getActiveWorkProcesses: apiMocks.getActiveWorkProcesses,
  getWorkProcessCategories: apiMocks.getWorkProcessCategories,
  getProductWorkProcesses: apiMocks.getProductWorkProcesses,
  updateWorkProcess: apiMocks.updateWorkProcess,
}));
vi.mock('../workflowApi', () => ({
  getProductProcessWorkflow: apiMocks.getProductProcessWorkflow,
  getProductProcessWorkflowActivation: apiMocks.getProductProcessWorkflowActivation,
  getWorkflowBomSyncPreflight: apiMocks.getWorkflowBomSyncPreflight,
  getProductConfigurationReadiness: apiMocks.getProductConfigurationReadiness,
  checkProductProcessWorkflowCompleteness: apiMocks.checkProductProcessWorkflowCompleteness,
  publishAndActivateProductProcessWorkflow: apiMocks.publishAndActivateProductProcessWorkflow,
  saveProductProcessWorkflowDraft: apiMocks.saveProductProcessWorkflowDraft,
  activateProductProcessWorkflow: apiMocks.activateProductProcessWorkflow,
  deactivateProductProcessWorkflow: apiMocks.deactivateProductProcessWorkflow,
  listProductProcessWorkflowVersions: vi.fn().mockResolvedValue({ success: true, data: [] }),
  getProductProcessWorkflowVersion: vi.fn().mockResolvedValue({ success: true, data: null }),
}));
vi.mock('@vue-flow/core', async () => {
  const { defineComponent } = await import('vue');
  return {
    MarkerType: { ArrowClosed: 'arrow-closed' },
    Position: { Right: 'right', Left: 'left' },
    Handle: defineComponent({ template: '<span />' }),
    SelectionMode: { Partial: 'partial' },
    VueFlow: defineComponent({ name: 'VueFlow', template: '<div />' }),
    useVueFlow: () => ({
      // 实测尺寸: 单测里给一个稳定高度, 让辅料 Cell 的间距计算走真实分支
      findNode: () => ({ dimensions: { width: 240, height: 400 } }),
      fitView: vi.fn(),
      getViewport: () => ({ x: 0, y: 0, zoom: 1 }),
      setViewport: vi.fn(),
    }),
  };
});
vi.mock('@vue-flow/background', async () => {
  const { defineComponent } = await import('vue');
  return { Background: defineComponent({ name: 'Background', template: '<div />' }) };
});
vi.mock('@vue-flow/controls', async () => {
  const { defineComponent } = await import('vue');
  return { Controls: defineComponent({ name: 'Controls', template: '<div />' }) };
});

describe('ProductProcessWorkflowEditor activation controls', () => {
  it.each(['en-US', 'it-IT'] as const)('localizes the apply controls and check dialog in %s', async (locale) => {
    setExplicitLocale(locale);
    const wrapper = mountEditor();
    try {
      await flushPromises();
      expect(wrapper.get('[data-testid="publish-workflow"]').text()).not.toMatch(/[\p{Script=Han}]/u);
      apiMocks.checkProductProcessWorkflowCompleteness.mockResolvedValue({ success: true, data: [missingCategory] });
      await (wrapper.vm as unknown as { publishWorkflow: () => Promise<void> }).publishWorkflow();
      const call = vi.mocked(ElMessageBox.confirm).mock.calls[0];
      expect(call).toBeDefined();
      expect(JSON.stringify(call.slice(1))).not.toMatch(/[\p{Script=Han}]/u);
      const dialog = mount(defineComponent({ render: () => call[0] as VNode }));
      try {
        expect(dialog.text()).toContain('Cut');
        expect(dialog.get('small').text()).toBeTruthy();
        expect(dialog.text()).not.toMatch(/[\p{Script=Han}]/u);
        expect(dialog.text()).not.toContain('production.workflow_completeness.');
      } finally {
        dialog.unmount();
      }
    } finally {
      wrapper.unmount();
      setExplicitLocale(undefined);
    }
  });

  beforeEach(() => {
    vi.clearAllMocks();
    vi.spyOn(ElMessageBox, 'confirm').mockResolvedValue('confirm');
    apiMocks.get.mockImplementation((url: string) => Promise.resolve({
      success: true,
      data: url.includes('/bom/recipes/by-product/')
        ? {
           id: 'R-1',
           version: 1,
           workflowId: 44,
           workflowDefinitionVersion: 1,
           workflowRevisionId: 71,
          workflowRevisionHash: 'revision-current',
          items: [{ id: 1, materialTypeId: 'RAW', materialName: 'Raw', unit: 'kg' }],
        }
        : url.endsWith('/product-types/PT-A')
          ? productOption('PT-A')
        : url.includes('/product-types')
        ? { content: [productOption('PT-A'), productOption('PT-B')] }
        : url.includes('/raw-material-types')
          ? [{ id: 'RAW', name: 'Raw', unit: 'kg', category: '原料' }]
          : [],
    }));
    apiMocks.post.mockResolvedValue({ success: true, data: null });
    apiMocks.checkProductProcessWorkflowCompleteness.mockResolvedValue({ success: true, data: [] });
    apiMocks.getProductConfigurationReadiness.mockResolvedValue({ success: true, data: { issues: [] } });
    apiMocks.getActiveWorkProcesses.mockResolvedValue({ success: true, data: [] });
    apiMocks.getWorkProcessCategories.mockResolvedValue({ success: true, data: [] });
    apiMocks.getProductWorkProcesses.mockResolvedValue({ success: true, data: [] });
    apiMocks.getProductProcessWorkflow.mockResolvedValue({
      success: true,
      data: definition('PT-A', 'DRAFT', 1, 43),
    });
    apiMocks.getProductProcessWorkflowActivation.mockResolvedValue({ success: true, data: null });
    apiMocks.getWorkflowBomSyncPreflight.mockResolvedValue({
      success: true,
      data: workflowBomPreflight('READY'),
    });
    apiMocks.publishAndActivateProductProcessWorkflow.mockResolvedValue({
      success: true,
      data: {
        workflow: definition('PT-A', 'PUBLISHED', 2, 44),
        activation: activation('PT-A', 44, 2),
        bomSync: workflowBomPreflight('READY'),
        idempotencyKey: 'publish-command-1',
        replayed: false,
      },
    });
  });

  const missingCategory = {
    code: 'PROCESS_CATEGORY_REQUIRED', nodeId: 'process', portId: null,
    messageKey: 'process_category', actionKey: 'process_category_action', parameters: { node: 'Cut' },
  };

  it.each(['en-US', 'it-IT'] as const)('keeps empty conflicts actionable in %s', async (locale) => {
    setExplicitLocale(locale);
    const wrapper = mountEditor();
    try {
      await flushPromises();
      const vm = wrapper.vm as unknown as { publishWorkflow: () => Promise<void> };
      apiMocks.getWorkflowBomSyncPreflight.mockResolvedValue({
        success: true, data: workflowBomPreflight('CONFLICT'),
      });
      await vm.publishWorkflow();
      await flushPromises();
      const alert = () => wrapper.get('[data-testid="workflow-bom-sync-preflight"]');
      expect(alert().text()).toContain(locale === 'en-US' ? 'prevents automatic sync' : 'impedisce la sincronizzazione automatica');
      expect(alert().text()).toContain(i18n.global.t('production.workflow_apply.preflight_resolution'));
      expect(alert().text()).not.toMatch(/\p{Script=Han}|production\.workflow_/u);
      expect(apiMocks.publishAndActivateProductProcessWorkflow).not.toHaveBeenCalled();
    } finally {
      wrapper.unmount();
      setExplicitLocale();
    }
  });

  it.each(['en-US', 'it-IT'] as const)('hides internal material IDs in %s', async (locale) => {
    setExplicitLocale(locale);
    const uuid = '640d37e7-a556-4ab5-9431-060dcb4bb7af';
    const unknown = locale === 'en-US' ? 'Unknown material' : 'Materiale sconosciuto';
    const node = shallowMount(WorkflowMaterialNode, {
      props: { data: { name: 'Farina', skuId: uuid }, kind: 'RAW_MATERIAL', canWrite: false,
        rawMaterialOptions: [], semiOptions: [], finishedOptions: [] },
    });
    try {
      expect.soft(node.get('.identity-row strong').text()).toBe('Farina');
      await node.setProps({ data: { name: uuid, skuId: 'RMT_internal', skuCode: 'RM-42' } });
      expect.soft(node.get('.material-name').text()).toBe(unknown);
      expect(node.get('.identity-row strong').text()).toBe('RM-42');
    } finally {
      node.unmount();
      setExplicitLocale();
    }
  });

  it.each(['en-US', 'it-IT'] as const)('renders conflict details without internal material labels in %s', async (locale) => {
    setExplicitLocale(locale);
    const wrapper = mountEditor();
    try {
      await flushPromises();
      const message = locale === 'en-US' ? 'Incompatible units' : 'Unità incompatibili';
      const issues = ['RMT_private', 'Farina'].map((materialName, index) => ({
        code: 'BOM_WORKFLOW_UPGRADE_UNIT_INCOMPATIBLE', materialTypeId: 'RMT_' + index,
        materialName, processNodeId: 'process', field: 'unit', message, action: null,
      }));
      apiMocks.getWorkflowBomSyncPreflight.mockResolvedValue({
        success: true, data: workflowBomPreflight('CONFLICT', issues),
      });
      await (wrapper.vm as unknown as { publishWorkflow: () => Promise<void> }).publishWorkflow();
      await flushPromises();
      const rows = wrapper.findAll('[data-testid="workflow-bom-sync-preflight"] li');
      expect(rows).toHaveLength(2);
      expect(rows[0].text()).toContain(message);
      expect(rows[0].text()).not.toContain('RMT_');
      expect(rows[1].text()).toContain('Farina');
      expect(apiMocks.publishAndActivateProductProcessWorkflow).not.toHaveBeenCalled();
    } finally {
      wrapper.unmount();
      setExplicitLocale();
    }
  });

  it.each(['en-US', 'it-IT'] as const)('uses the product name for missing BOM instead of a UUID in %s', async (locale) => {
    setExplicitLocale(locale);
    const uuid = '640d37e7-a556-4ab5-9431-060dcb4bb7af';
    const graph = definition(uuid, 'DRAFT', 1, 43);
    graph.nodes[2].data.name = uuid;
    apiMocks.getProductProcessWorkflow.mockResolvedValue({ success: true, data: graph });
    const get = apiMocks.get.getMockImplementation()!;
    apiMocks.get.mockImplementation((url: string) => url.includes('/bom/recipes/by-product/')
      ? Promise.resolve({ success: true, data: null }) : get(url));
    const wrapper = mountEditor(uuid);
    try {
      await flushPromises();
      const text = wrapper.get('[data-testid="workflow-version-status-toggle"]').text();
      expect(text).toContain(locale === 'en-US' ? 'No BOM' : 'Distinta base assente');
      expect(text).not.toContain(uuid);
      expect(text).toContain('Product A');
      await wrapper.get('[data-testid="workflow-version-status-toggle"]').trigger('click');
      const row = wrapper.get('[data-testid="workflow-version-status-row"]').text();
      expect(row).toContain('Product A');
      expect(row).not.toContain(uuid);
      expect(row).not.toMatch(/\p{Script=Han}|RMT_/u);
      expect(row).toContain(locale === 'en-US'
        ? 'No active BOM. Configure auxiliary materials or packaging in the cells below to automatically create the first draft.'
        : 'Nessuna distinta base attiva. Configura i materiali ausiliari o gli imballaggi nelle celle qui sotto per creare automaticamente la prima bozza.');
      const detail = wrapper.get('.version-status-detail');
      expect(detail.get('.version-status-hint').text()).toBe(locale === 'en-US'
        ? 'The canvas shows auxiliary materials and packaging from the editable version. Edit quantities and batch order in the corresponding cells of the process steps below. On publication, the system reruns the authoritative checks and syncs automatically.'
        : 'Il diagramma mostra i materiali ausiliari e gli imballaggi della versione modificabile. Modifica le quantità e la sequenza dei lotti nelle celle corrispondenti delle fasi qui sotto. Alla pubblicazione, il sistema ripete i controlli definitivi e sincronizza i dati automaticamente.');
      expect(detail.text()).not.toMatch(/\p{Script=Han}|RMT_/u);
      expect(detail.text()).not.toContain(uuid);
      setExplicitLocale();
      await flushPromises();
      expect(detail.get('.version-status-hint').text()).toBe('画布上的辅料 / 包材显示的是可编辑版本的内容；用量与锅序直接在下方工序的 辅料 / 包材 cell 上改，发布时系统会重新执行权威检查并自动同步。');
      expect(detail.text()).toContain('Product A');
      expect(detail.text()).not.toContain(uuid);
      expect(detail.text()).not.toContain('RMT_');
      expect(wrapper.get('[data-testid="workflow-version-status-row"]').text())
        .toContain('还没有生效 BOM —— 在下方辅料 / 包材 cell 上配置即可自动建首版草稿');
    } finally {
      wrapper.unmount();
      setExplicitLocale();
    }
  });

  it('shows an existing BOM draft without an active version across locale changes', async () => {
    apiMocks.getProductProcessWorkflow.mockResolvedValue({ success: true, data: definition('PT-A', 'DRAFT', 1, 43) });
    const draft = { id: 'RMT_draft', version: 4, status: 'DRAFT', items: [] };
    const get = apiMocks.get.getMockImplementation()!;
    apiMocks.get.mockImplementation((url: string) => {
      if (url.endsWith('/seasoning/workspace')) return Promise.resolve({ success: true, data: { processes: [] } });
      if (!url.includes('/bom/recipes/by-product/')) return get(url);
      return Promise.resolve({ success: true, data: url.endsWith('/versions') ? [draft] : null });
    });
    const wrapper = mountEditor();
    try {
      await flushPromises();
      const vm = wrapper.vm as unknown as {
        bomStatusBySku: Record<string, unknown>;
        bomBubbleText: (line: unknown) => string;
      };
      const toggle = wrapper.get('[data-testid="workflow-version-status-toggle"]');
      await toggle.trigger('click');
      for (const [locale, status, action] of [
        ['en-US', 'BOM draft v4 is not active', 'Activate this draft'],
        ['it-IT', 'Bozza v4 della distinta base non attiva', 'Attiva questa bozza'],
        ['zh-CN', 'BOM 草稿 v4 未生效', '生效该草稿'],
        [pseudoLocale, 'BOM 草稿 v4 未生效', pseudoMessage('生效该草稿')],
        ['en-US', 'BOM draft v4 is not active', 'Activate this draft'],
      ] as const) {
        await setExplicitLocale(locale);
        await flushPromises();
        const line = vm.bomStatusBySku['PT-A'];
        expect(line).toMatchObject({ activeVersion: null, draftVersion: 4 });
        expect.soft(vm.bomBubbleText(line)).toBe(status);
        expect.soft(toggle.text()).toContain(status);
        const row = wrapper.get('[data-testid="workflow-version-status-row"]');
        expect.soft(row.text()).toContain(status);
        expect.soft(row.text()).not.toMatch(/first draft|prima bozza|首版草稿/);
        expect(row.get('[data-testid="bom-draft-activate"]').text()).toBe(`${action} →`);
      }
    } finally {
      wrapper.unmount();
      setExplicitLocale();
    }
  });

  it.each(['en-US', 'it-IT'] as const)('protects BOM draft activation in %s', async (locale) => {
    setExplicitLocale(locale);
    const en = locale === 'en-US';
    const name = en ? '640d37e7-a556-4ab5-9431-060dcb4bb7af' : 'RMT_private';
    const graph = definition('PT-A', 'DRAFT', 1, 43);
    graph.nodes[2].data.name = name;
    apiMocks.getProductProcessWorkflow.mockResolvedValue({ success: true, data: graph });
    const active = { id: 'active', version: 3, status: 'ACTIVE', items: [] };
    const draft = { id: 'RMT_draft', version: 4, status: 'DRAFT', items: [] };
    const get = apiMocks.get.getMockImplementation()!;
    apiMocks.get.mockImplementation((url: string) => {
      if (url.endsWith('/seasoning/workspace')) return Promise.resolve({ success: true, data: { processes: [] } });
      if (!url.includes('/bom/recipes/by-product/')) return get(url);
      return Promise.resolve({ success: true, data: url.endsWith('/versions') ? [draft, active] : active });
    });
    const success = vi.spyOn(ElMessage, 'success').mockImplementation(() => ({ close: vi.fn() }) as never);
    const error = vi.spyOn(ElMessage, 'error').mockImplementation(() => ({ close: vi.fn() }) as never);
    const wrapper = mountEditor();
    try {
      await flushPromises();
      const vm = wrapper.vm as unknown as {
        bomStatusBySku: Record<string, unknown>;
        bomBubbleText: (line: unknown) => string;
      };
      expect.soft(vm.bomBubbleText(vm.bomStatusBySku['PT-A'])).toBe(en
        ? 'BOM draft v4 is not active' : 'Bozza v4 della distinta base non attiva');
      await wrapper.get('[data-testid="workflow-version-status-toggle"]').trigger('click');
      const click = async () => {
        await wrapper.get('[data-testid="bom-draft-activate"]').trigger('click');
        await flushPromises();
      };
      vi.mocked(ElMessageBox.confirm).mockRejectedValueOnce('cancel');
      await click();
      expect(apiMocks.post).not.toHaveBeenCalled();
      const [body, title, options] = vi.mocked(ElMessageBox.confirm).mock.calls[0];
      expect.soft(body).toContain('Product A');
      expect.soft(body).toContain('v4');
      expect.soft(body).toContain(en ? 'only active BOM' : 'unica distinta base attiva');
      expect.soft(body).not.toMatch(/\p{Script=Han}|RMT_|640d37e7/u);
      expect.soft(title).toBe(en ? 'Activate BOM draft' : 'Attiva la bozza della distinta base');
      expect.soft(options).toMatchObject({
        confirmButtonText: en ? 'Activate' : 'Attiva', cancelButtonText: en ? 'Cancel' : 'Annulla', type: 'warning',
      });
      await click();
      expect(apiMocks.post).toHaveBeenCalledTimes(1);
      expect(apiMocks.post.mock.calls[0][0]).toBe('/F006/bom/recipes/RMT_draft/activate');
      expect.soft(success).toHaveBeenCalledWith(en ? 'BOM draft activated for Product A' : 'Bozza della distinta base attivata per Product A');
      apiMocks.post.mockResolvedValueOnce({ success: false });
      await click();
      expect.soft(error).toHaveBeenLastCalledWith(en ? 'Activation failed. See the BOM page for details.'
        : 'Attivazione non riuscita. Consulta la pagina della distinta base per i dettagli.');
      apiMocks.post.mockRejectedValueOnce(null);
      await click();
      expect.soft(error).toHaveBeenLastCalledWith(en ? 'Activation failed. Try again later.'
        : 'Attivazione non riuscita. Riprova più tardi.');
    } finally {
      wrapper.unmount();
      success.mockRestore();
      error.mockRestore();
      setExplicitLocale();
    }
  });

  it.each(['en-US', 'it-IT'] as const)('localizes an unnamed second output without a BOM in %s', async (locale) => {
    setExplicitLocale(locale);
    const graph = definition('PT-A', 'DRAFT', 1, 43);
    graph.nodes.push({
      ...graph.nodes[2], id: 'finished-b',
      data: { ...graph.nodes[2].data, skuId: 'PT-B', name: '' },
    });
    apiMocks.getProductProcessWorkflow.mockResolvedValue({ success: true, data: graph });
    const get = apiMocks.get.getMockImplementation()!;
    apiMocks.get.mockImplementation((url: string) => url.includes('/bom/recipes/by-product/')
      ? Promise.resolve({ success: true, data: null }) : get(url));
    const wrapper = mountEditor();
    try {
      await flushPromises();
      const detail = wrapper.get('.version-status-detail');
      const rows = detail.findAll('[data-testid="workflow-version-status-row"]');
      expect(rows).toHaveLength(2);
      expect(rows[1].get('strong').text()).toBe(locale === 'en-US' ? 'Unnamed material' : 'Materiale senza nome');
      expect(rows[1].text()).toContain(locale === 'en-US' ? 'No active BOM' : 'Nessuna distinta base attiva');
      expect(detail.text()).not.toContain('PT-B');
      expect(wrapper.get('[data-testid="workflow-version-status-toggle"]').text()).not.toContain('PT-B');
    } finally {
      wrapper.unmount();
      setExplicitLocale();
    }
  });

  it.each(['en-US', 'it-IT'] as const)('localizes mixed BOM versions per product in %s', async (locale) => {
    setExplicitLocale(locale);
    const uuid = '640d37e7-a556-4ab5-9431-060dcb4bb7af';
    const graph = definition(uuid, 'DRAFT', 1, 43);
    graph.nodes[2].data.name = uuid;
    graph.nodes[0].data.name = 'RMT_private';
    graph.nodes.push({
      ...graph.nodes[2], id: 'finished-b',
      data: { ...graph.nodes[2].data, skuId: 'PT-B', name: 'Product B' },
    });
    apiMocks.getProductProcessWorkflow.mockResolvedValue({ success: true, data: graph });
    const active = { id: 'RMT_active', version: 3, status: 'ACTIVE', items: [] };
    const draft = { id: 'RMT_draft', version: 4, status: 'DRAFT', items: [] };
    const get = apiMocks.get.getMockImplementation()!;
    apiMocks.get.mockImplementation((url: string) => {
      if (url.endsWith('/seasoning/workspace')) return Promise.resolve({ success: true, data: { processes: [] } });
      if (!url.includes('/bom/recipes/by-product/')) return get(url);
      const isB = url.includes('/PT-B/');
      return Promise.resolve({ success: true, data: url.endsWith('/versions')
        ? (isB ? [draft, active] : []) : (isB ? active : null) });
    });
    const wrapper = mountEditor(uuid);
    try {
      await flushPromises();
      const detail = wrapper.get('.version-status-detail');
      const rows = detail.findAll('[data-testid="workflow-version-status-row"]');
      expect(rows).toHaveLength(2);
      const [a, b] = ['Product A', 'Product B'].map(name => rows.find(row => row.get('strong').text() === name)!);
      const button = '[data-testid="bom-draft-activate"]';
      const english = locale === 'en-US';
      const summary = wrapper.get('[data-testid="workflow-version-status-toggle"]').text();
      expect(summary).toContain(english ? 'Suggested location' : 'Posizione suggerita');
      expect(summary).not.toMatch(/\p{Script=Han}|RMT_|PT-B/u);
      expect(summary).not.toContain(uuid);
      expect(detail.get('[data-testid="pending-anchor-move"]').text())
        .toContain(english ? 'raw material split' : 'suddivisione della materia prima');
      expect(a.text()).toContain(english ? 'No active BOM' : 'Nessuna distinta base attiva');
      expect(a.text()).not.toMatch(/v[34]/);
      expect(a.find(button).exists()).toBe(false);
      expect.soft(b.get(button).text()).toBe(english ? 'Activate this draft →' : 'Attiva questa bozza →');
      expect.soft(b.text()).toContain(english ? 'Active BOM v3' : 'Distinta base attiva v3');
      expect(b.text()).toContain(english ? 'no auxiliary materials or packaging configured'
        : 'nessun materiale ausiliario o imballaggio configurato');
      expect.soft(b.text()).toContain(english ? 'BOM draft v4 is not active' : 'Bozza v4 della distinta base non attiva');
      expect.soft(detail.text()).not.toMatch(/\p{Script=Han}|RMT_|PT-B/u);
      expect(detail.text()).not.toContain(uuid);
      setExplicitLocale();
      await flushPromises();
      expect(a.text()).toContain('还没有生效 BOM');
      expect(detail.text()).toContain('系统研判：原料分流');
      expect(b.text()).toContain('BOM 生效 v3（还没配辅料 / 包材）· BOM 草稿 v4 未生效');
      expect(b.get(button).text()).toBe('生效该草稿 →');
      expect(detail.text()).not.toContain(uuid);
      expect(detail.text()).not.toMatch(/RMT_|PT-B/);
    } finally {
      wrapper.unmount();
      setExplicitLocale();
    }
  });

  it('renders missing BOM and completeness status in Italian', async () => {
    setExplicitLocale('it-IT');
    vi.useFakeTimers();
    const get = apiMocks.get.getMockImplementation()!;
    apiMocks.get.mockImplementation((url: string) => url.includes('/bom/recipes/by-product/')
      ? Promise.resolve({ success: true, data: null }) : get(url));
    apiMocks.checkProductProcessWorkflowCompleteness.mockResolvedValue({
      success: true, data: [missingCategory, { ...missingCategory, nodeId: 'raw' }],
    });
    const wrapper = mountEditor();
    try {
      await flushPromises();
      await vi.advanceTimersByTimeAsync(500);
      const toggle = wrapper.get('[data-testid="workflow-version-status-toggle"]');
      const badge = wrapper.get('[data-testid="workflow-completeness-badge"]');
      expect(toggle.text() + badge.text()).not.toMatch(/\p{Script=Han}|RMT_/u);
      expect(toggle.text()).toContain('Distinta base assente');
      expect(toggle.get('.version-status-more').text()).toBe('Dettagli');
      expect(badge.text()).toBe('2 problemi');
    } finally {
      wrapper.unmount();
      vi.useRealTimers();
      setExplicitLocale();
    }
  });

  it.each([['Farina', 'Farina'], ['RMT_internal', 'Materiale sconosciuto'], ['', 'Materiale sconosciuto']])(
    'renders the Italian unit warning without internal identifiers for "%s"', (name, display) => {
      setExplicitLocale('it-IT');
      const graph = definition('PT-A', 'DRAFT', 1, 43);
      const data = { name, skuId: 'RMT_internal', bound: true };
      graph.nodes[0].data = data;
      const issue = reconcileWorkflowUnits(graph, { products: {} }).errors.find(error => error.nodeId === 'raw')!;
      const wrapper = shallowMount(WorkflowMaterialNode, {
        props: { data, kind: 'RAW_MATERIAL', unitError: issue.message, canWrite: false,
          rawMaterialOptions: [], semiOptions: [], finishedOptions: [] },
      });
      try {
        const warning = wrapper.get('[data-testid="unit-error"]').text();
        expect(warning + wrapper.get('.identity-row').text() + wrapper.get('.material-name').text())
          .not.toMatch(/\p{Script=Han}|RMT_/u);
        expect(warning).toContain(`Manca l’unità principale per ${display}`);
        expect(wrapper.get('.identity-row strong').text()).toBe(display);
      } finally {
        wrapper.unmount();
        setExplicitLocale();
      }
    },
  );

  it('rechecks after an edit and locates the issue from the grouped canvas panel', async () => {
    vi.useFakeTimers();
    const wrapper = mountEditor();
    try {
      apiMocks.checkProductProcessWorkflowCompleteness.mockImplementation(
        (_factory: string, _product: string, graph: ProductProcessWorkflowDefinition) => Promise.resolve({
          success: true,
          data: graph.nodes.find((node) => node.id === 'process')?.data.processCategory ? [] : [missingCategory],
        }),
      );
      await flushPromises();
      await vi.advanceTimersByTimeAsync(500);
      const badge = wrapper.get('[data-testid="workflow-completeness-badge"]');
      expect(badge.text()).toBe('1 个遗漏');
      expect(badge.element.closest('.canvas-shell')).not.toBeNull();
      expect(badge.element.closest('.toolbar-actions')).toBeNull();
      await badge.trigger('click');
      const panel = wrapper.get('[data-testid="workflow-completeness-panel"]');
      expect(panel.get('h4').text()).toBe('Cut');
      await panel.get('button').trigger('click');
      const vm = wrapper.vm as unknown as {
        selectedNodeId: string;
        flowNodes: Array<{ id: string; class?: string }>;
        updateProcessData: (id: string, patch: { processCategory: string }) => void;
      };
      expect(vm.selectedNodeId).toBe('process');
      expect(vm.flowNodes.find((node) => node.id === 'process')?.class).toContain('wf-completeness-target');
      vm.updateProcessData('process', { processCategory: '包装' });
      await nextTick();
      await vi.advanceTimersByTimeAsync(500);
      expect(badge.text()).toBe('检查通过');
      expect(apiMocks.checkProductProcessWorkflowCompleteness).toHaveBeenCalledTimes(2);
    } finally {
      wrapper.unmount();
      vi.useRealTimers();
    }
  });

  it('groups repeated warnings by same-named process and locates each distinct canvas node', async () => {
    vi.useFakeTimers();
    const graph = definition('PT-A', 'DRAFT', 1, 43);
    const process = graph.nodes.find(node => node.id === 'process')!;
    graph.nodes.push(
      { ...process, id: 'process-b', position: { x: 320, y: 480 } },
      { ...process, id: 'process-c', position: { x: 320, y: 960 } },
    );
    const ids = ['process', 'process-b', 'process-c'];
    const repeatedIssues = ids.map(nodeId => ({ ...missingCategory, nodeId }));
    const missingYield = { ...missingCategory, nodeId: 'process-b', code: 'STANDARD_YIELD_INVALID', message: 'Missing yield' };
    apiMocks.getProductProcessWorkflow.mockResolvedValue({ success: true, data: graph });
    apiMocks.checkProductProcessWorkflowCompleteness.mockResolvedValue({
      success: true, data: [...repeatedIssues, missingYield],
    });
    const wrapper = mountEditor();
    try {
      await flushPromises();
      await vi.advanceTimersByTimeAsync(500);
      const badge = wrapper.get('[data-testid="workflow-completeness-badge"]');
      expect(badge.text()).toBe('4 个遗漏');
      for (const [index, id] of ids.entries()) {
        await badge.trigger('click');
        const panel = wrapper.get('[data-testid="workflow-completeness-panel"]');
        const groups = panel.findAll('section');
        expect(groups.map(group => group.get('h4').text())).toEqual(['第 1 道 · Cut', '第 2 道 · Cut', '第 3 道 · Cut']);
        expect(groups.map(group => group.findAll('button').length)).toEqual([1, 2, 1]);
        await groups[index].get('button').trigger('click');
        const vm = wrapper.vm as unknown as { selectedNodeId: string; flowNodes: Array<{ id: string; class?: string }> };
        expect(vm.selectedNodeId).toBe(id);
        expect(vm.flowNodes.filter(node => node.class?.includes('wf-completeness-target')).map(node => node.id)).toEqual([id]);
      }
    } finally {
      wrapper.unmount();
      vi.useRealTimers();
    }
  });

  it('shows save warnings and submits acknowledgment only after 仍然保存', async () => {
    const wrapper = mountEditor();
    try {
      await flushPromises();
      (wrapper.vm as unknown as { dirty: boolean }).dirty = true;
      apiMocks.checkProductProcessWorkflowCompleteness.mockResolvedValue({ success: true, data: [missingCategory] });
      apiMocks.saveProductProcessWorkflowDraft.mockResolvedValue({
        success: true, data: definition('PT-A', 'DRAFT', 1, 43),
      });
      let confirm!: () => void;
      vi.mocked(ElMessageBox.confirm).mockImplementationOnce(() => new Promise((resolve) => {
        confirm = () => resolve('confirm');
      }));
      await nextTick();
      await wrapper.get('[data-testid="save-workflow"]').trigger('click');
      await flushPromises();
      expect(ElMessageBox.confirm).toHaveBeenCalledWith(expect.any(Object), '保存前检查',
        expect.objectContaining({ confirmButtonText: '仍然保存', cancelButtonText: '去修改' }));
      expect(apiMocks.saveProductProcessWorkflowDraft).not.toHaveBeenCalled();
      confirm();
      await flushPromises();
      expect(apiMocks.saveProductProcessWorkflowDraft).toHaveBeenCalledWith('F006', 'PT-A',
        expect.objectContaining({ completenessAcknowledged: true }));
    } finally {
      wrapper.unmount();
    }
  });

  it('keeps the same draft unsaved when the user chooses 去修改', async () => {
    vi.useFakeTimers();
    const wrapper = mountEditor();
    try {
      await flushPromises();
      (wrapper.vm as unknown as { dirty: boolean }).dirty = true;
      apiMocks.checkProductProcessWorkflowCompleteness.mockResolvedValue({ success: true, data: [missingCategory] });
      vi.mocked(ElMessageBox.confirm).mockRejectedValueOnce('cancel');
      await nextTick();
      await wrapper.get('[data-testid="save-workflow"]').trigger('click');
      await flushPromises();
      (wrapper.vm as unknown as {
        onViewportChangeEnd: (value: { x: number; y: number; zoom: number }) => void;
      }).onViewportChangeEnd({ x: 24, y: 18, zoom: 1 });
      await vi.advanceTimersByTimeAsync(3000);
      expect(apiMocks.saveProductProcessWorkflowDraft).not.toHaveBeenCalled();
      expect(wrapper.get('[data-testid="workflow-completeness-panel"]').text())
        .toContain(i18n.global.t('production.workflow_completeness.process_category'));
    } finally {
      wrapper.unmount();
      vi.useRealTimers();
    }
  });

  it('checks again before applying and flags the exact publish command for audit', async () => {
    const wrapper = mountEditor();
    try {
      await flushPromises();
      apiMocks.checkProductProcessWorkflowCompleteness.mockResolvedValue({ success: true, data: [missingCategory] });
      await (wrapper.vm as unknown as { publishWorkflow: () => Promise<void> }).publishWorkflow();
      expect(ElMessageBox.confirm).toHaveBeenCalledWith(expect.any(Object), i18n.global.t('production.workflow_apply.check_apply'),
        expect.objectContaining({ confirmButtonText: i18n.global.t('production.workflow_apply.apply_anyway') }));
      expect(apiMocks.publishAndActivateProductProcessWorkflow).toHaveBeenCalledWith('F006', 'PT-A',
        expect.objectContaining({ completenessAcknowledged: true, revisionId: 71, revisionHash: 'revision-current' }));
    } finally {
      wrapper.unmount();
    }
  });

  it('does not apply an edited graph using the previous completeness confirmation', async () => {
    const readiness = deferred<{ success: boolean; data: { issues: unknown[] } }>();
    apiMocks.getProductConfigurationReadiness.mockReturnValueOnce(readiness.promise);
    apiMocks.checkProductProcessWorkflowCompleteness.mockResolvedValue({ success: true, data: [missingCategory] });
    const wrapper = mountEditor();
    try {
      await flushPromises();
      const vm = wrapper.vm as unknown as {
        publishWorkflow: () => Promise<void>;
        updateProcessData: (id: string, patch: { processCategory: string }) => void;
      };
      const publish = vm.publishWorkflow();
      await flushPromises();
      expect(ElMessageBox.confirm).toHaveBeenCalledWith(expect.any(Object), i18n.global.t('production.workflow_apply.check_apply'), expect.any(Object));
      expect(apiMocks.getProductConfigurationReadiness).toHaveBeenCalledTimes(1);
      vm.updateProcessData('process', { processCategory: '包装' });
      readiness.resolve({ success: true, data: { issues: [] } });
      await publish;
      expect(apiMocks.publishAndActivateProductProcessWorkflow).not.toHaveBeenCalled();
    } finally {
      wrapper.unmount();
    }
  });

  it('#12a: 发布即启用当前版本 (一步), 不再有单独的「启用版本」按钮', async () => {
    const wrapper = mountEditor();
    await flushPromises();

    await (wrapper.vm as unknown as { publishWorkflow: () => Promise<void> }).publishWorkflow();
    await flushPromises();

    expect((wrapper.vm as unknown as { unitIssues: unknown[] }).unitIssues).toEqual([]);
    expect((wrapper.vm as unknown as { publishBindingErrors: unknown[] }).publishBindingErrors).toEqual([]);
    expect((wrapper.vm as unknown as { bomMissingProducts: unknown[] }).bomMissingProducts).toEqual([]);
    expect(apiMocks.publishAndActivateProductProcessWorkflow).toHaveBeenCalledTimes(1);
    // BOM 同步、Workflow 发布和启用由一个服务端事务完成，前端不再发第二个 activate 请求。
    expect(apiMocks.activateProductProcessWorkflow).not.toHaveBeenCalled();
    // 单独的「启用版本」按钮已移除
    expect(wrapper.find('[data-testid="activate-workflow"]').exists()).toBe(false);
    // 版本记录浏览按钮存在 (#12b)
    expect(wrapper.find('[data-testid="browse-versions"]').exists()).toBe(true);
  });

  it('disables republishing when the currently displayed version is already enabled and clean', async () => {
    apiMocks.getProductProcessWorkflow.mockResolvedValue({
      success: true,
      data: definition('PT-A', 'PUBLISHED', 2, 44),
    });
    apiMocks.getProductProcessWorkflowActivation.mockResolvedValue({
      success: true,
      data: activation('PT-A', 44, 2),
    });

    const wrapper = mountEditor();
    await flushPromises();
    const vm = wrapper.vm as unknown as {
      publishDisabledReason: string;
      publishWorkflow: () => Promise<void>;
    };

    expect(vm.publishDisabledReason).toContain('v2 已发布并启用');
    const publishButton = wrapper.get('[data-testid="publish-workflow"]');
    expect(publishButton.attributes('disabled')).toBeDefined();
    expect(publishButton.text()).toBe(i18n.global.t('production.workflow_apply.applied'));
    expect(publishButton.attributes('plain')).toBe('true');

    await vm.publishWorkflow();
    expect(apiMocks.publishAndActivateProductProcessWorkflow).not.toHaveBeenCalled();
  });

  it.each([
    ['zh-CN', '未配置辅料', '自动同步并发布', '确认同步并发布', '当前没有配置辅料'],
    ['en-US', 'No auxiliary ingredients configured', 'Sync and publish automatically', 'Confirm sync and publish', 'No auxiliary ingredients are configured'],
    ['it-IT', 'Ingredienti ausiliari non configurati', 'Sincronizza e pubblica automaticamente', 'Conferma sincronizzazione e pubblicazione', 'Non sono configurati ingredienti ausiliari'],
  ] as const)('localizes both republish confirmations in %s', async (locale, auxiliary, sync, confirm, body) => {
    await setExplicitLocale(locale);
    apiMocks.getProductProcessWorkflowActivation.mockResolvedValue({ success: true, data: activation('PT-A', 44, 1) });
    apiMocks.getProductConfigurationReadiness.mockResolvedValue({
      success: true,
      data: { issues: [{ code: 'BOM_SEASONING_ABSENT', message: '当前没有配置辅料', severity: 'WARNING' }] },
    });
    apiMocks.getWorkflowBomSyncPreflight.mockResolvedValue({
      success: true,
      data: workflowBomPreflight('AUTO_MIGRATABLE'),
    });
    const wrapper = mountEditor();
    try {
      await flushPromises();
      await wrapper.get('[data-testid="publish-workflow"]').trigger('click');
      await flushPromises();
      const calls = vi.mocked(ElMessageBox.confirm).mock.calls;
      expect(calls).toHaveLength(2);
      expect(calls[0][0]).toContain(body);
      expect(calls[0][1]).toBe(auxiliary);
      expect(calls[1][1]).toBe(sync);
      expect(calls[1][2]).toMatchObject({ confirmButtonText: confirm });
      if (locale !== 'zh-CN') expect(JSON.stringify(calls)).not.toMatch(/\p{Script=Han}/u);
      expect(apiMocks.publishAndActivateProductProcessWorkflow).toHaveBeenCalledTimes(1);
    } finally {
      wrapper.unmount();
      await setExplicitLocale(undefined);
    }
  });

  it('keeps publish available for a saved v2 draft while v1 is enabled', async () => {
    apiMocks.getProductProcessWorkflow.mockResolvedValue({
      success: true,
      data: definition('PT-A', 'DRAFT', 2, 45),
    });
    apiMocks.getProductProcessWorkflowActivation.mockResolvedValue({
      success: true,
      data: activation('PT-A', 44, 1),
    });

    const wrapper = mountEditor();
    await flushPromises();
    const vm = wrapper.vm as unknown as {
      publishDisabledReason: string;
      publishWorkflow: () => Promise<void>;
    };

    expect(vm.publishDisabledReason).toBe('');
    const publishButton = wrapper.get('[data-testid="publish-workflow"]');
    expect(publishButton.attributes('disabled')).toBe('false');
    expect(publishButton.text()).toBe(i18n.global.t('production.workflow_apply.apply'));
    await vm.publishWorkflow();
    await flushPromises();
    expect(apiMocks.publishAndActivateProductProcessWorkflow).toHaveBeenCalledTimes(1);
  });

  it('automatically migrates an older active BOM without prompting the user to go configure BOM manually', async () => {
    const current = definition('PT-A', 'DRAFT', 2, 45);
    current.revisionId = 222;
    current.revisionHash = 'revision-222';
    apiMocks.getProductProcessWorkflow.mockResolvedValue({ success: true, data: current });
    apiMocks.getProductProcessWorkflowActivation.mockResolvedValue({
      success: true,
      data: activation('PT-A', 44, 1),
    });
    apiMocks.get.mockImplementation((url: string) => Promise.resolve({
      success: true,
      data: url.includes('/bom/recipes/by-product/')
        ? {
          id: 'BOM-V1',
           version: 1,
           status: 'ACTIVE',
           workflowId: 44,
           workflowDefinitionVersion: 1,
           workflowRevisionId: 175,
          workflowRevisionHash: 'revision-175',
          items: [{ materialTypeId: 'RAW', materialName: 'Raw', unit: 'kg' }],
        }
        : url.endsWith('/product-types/PT-A')
          ? productOption('PT-A')
          : url.includes('/product-types')
            ? { content: [productOption('PT-A'), productOption('PT-B')] }
            : url.includes('/raw-material-types')
              ? [{ id: 'RAW', name: 'Raw', unit: 'kg', category: '原料' }]
              : [],
    }));

    const wrapper = mountEditor();
    await flushPromises();
    const vm = wrapper.vm as unknown as {
      bomProductionMismatchProducts: Array<{ id: string; name: string }>;
      publishWorkflow: () => Promise<void>;
    };

    expect(vm.bomProductionMismatchProducts).toEqual([]);
    // 2026-08-11: 三条 BOM 横幅 + 工艺草稿横幅并成一条「版本状态」折叠条。
    // 断言意图不变: 没有不一致时不许说不一致; 草稿 vs 生产的上下文必须仍然看得见。
    // 折叠摘要里就能看到「在编的是草稿, 生产用的是哪一版」—— 这条信息不许被折进详情。
    expect(wrapper.get('[data-testid="workflow-version-status-toggle"]').text())
      .toContain('生产用 v1');
    expect(wrapper.get('[data-testid="workflow-version-status"]').text())
      .not.toContain('与已启用工艺不一致');

    apiMocks.getWorkflowBomSyncPreflight.mockResolvedValue({
      success: true,
      data: {
        ...workflowBomPreflight('AUTO_MIGRATABLE'),
        targetWorkflowRevisionId: 222,
      },
    });
    apiMocks.publishAndActivateProductProcessWorkflow.mockResolvedValue({
      success: true,
      data: {
        workflow: definition('PT-A', 'PUBLISHED', 2, 45),
        activation: activation('PT-A', 45, 2),
        bomSync: workflowBomPreflight('AUTO_MIGRATABLE'),
        idempotencyKey: 'publish-command-migrate',
        replayed: false,
      },
    });

    await vm.publishWorkflow();
    await flushPromises();

    expect(apiMocks.publishAndActivateProductProcessWorkflow).toHaveBeenCalledTimes(1);
    expect(apiMocks.activateProductProcessWorkflow).not.toHaveBeenCalled();
    // 抽屉已下线(Task 3 2026-08-05): 不再有 bomDrawerVisible 状态可断言。发布前已在上面
    // 断言过 bomProductionMismatchProducts 为空且不显示 mismatch 横幅, 这就是本用例
    // "没有把用户推去手动配置 BOM" 的核心断言, 发布调用本身的效果已由上面两行覆盖。
  });

  it('shows a production mismatch only when the active BOM differs from the enabled Workflow', async () => {
    apiMocks.getProductProcessWorkflow.mockResolvedValue({
      success: true,
      data: definition('PT-A', 'DRAFT', 2, 45),
    });
    apiMocks.getProductProcessWorkflowActivation.mockResolvedValue({
      success: true,
      data: activation('PT-A', 44, 1),
    });
    apiMocks.get.mockImplementation((url: string) => Promise.resolve({
      success: true,
      data: url.includes('/bom/recipes/by-product/')
        ? {
          id: 'BOM-V1',
          version: 1,
          status: 'ACTIVE',
          workflowId: 43,
          workflowDefinitionVersion: 1,
          workflowRevisionId: 175,
          workflowRevisionHash: 'revision-175',
          items: [{ materialTypeId: 'RAW', materialName: 'Raw', unit: 'kg' }],
        }
        : url.endsWith('/product-types/PT-A')
          ? productOption('PT-A')
          : url.includes('/product-types')
            ? { content: [productOption('PT-A'), productOption('PT-B')] }
            : url.includes('/raw-material-types')
              ? [{ id: 'RAW', name: 'Raw', unit: 'kg', category: '原料' }]
              : [],
    }));

    const wrapper = mountEditor();
    await flushPromises();
    const vm = wrapper.vm as unknown as {
      bomProductionMismatchProducts: Array<{ id: string; name: string }>;
    };

    expect(vm.bomProductionMismatchProducts).toEqual([{ id: 'PT-A', name: 'Finished' }]);
    // 「生效 BOM 与已启用工艺不一致」是陈述性的(发布时自动同步), 不触发自动展开 ——
    // 但必须真的在详情里, 一次点击就能看到, 不能悄悄消失。
    await wrapper.get('[data-testid="workflow-version-status-toggle"]').trigger('click');
    await flushPromises();
    expect(
      wrapper.findAll('[data-testid="workflow-version-status-row"]')
        .map((row) => row.text()).join(' | '),
    ).toContain('与已启用工艺不一致');
    try {
      for (const locale of ['en-US', 'it-IT'] as const) {
        setExplicitLocale(locale);
        await flushPromises();
        const row = wrapper.get('[data-testid="workflow-version-status-row"]').text();
        expect.soft(row).toContain(locale === 'en-US'
          ? 'Differs from the enabled workflow. Syncs automatically on publication.'
          : 'Differisce dal flusso di lavoro attivo. Sincronizzazione automatica alla pubblicazione.');
        expect.soft(row).not.toMatch(/\p{Script=Han}/u);
      }
    } finally {
      setExplicitLocale();
    }
  });

  it('cancels a pending autosave when publish starts and does not recreate a draft after success', async () => {
    vi.useFakeTimers();
    try {
      const savedDraft = definition('PT-A', 'DRAFT', 1, 43);
      apiMocks.saveProductProcessWorkflowDraft.mockResolvedValue({
        success: true,
        data: savedDraft,
      });
      const wrapper = mountEditor();
      await flushPromises();
      const vm = wrapper.vm as unknown as {
        dirty: boolean;
        publishWorkflow: () => Promise<void>;
      };
      vm.dirty = true;
      await nextTick();

      await vm.publishWorkflow();
      await flushPromises();
      expect(apiMocks.saveProductProcessWorkflowDraft).toHaveBeenCalledTimes(1);

      await vi.advanceTimersByTimeAsync(3000);
      await flushPromises();
      expect(apiMocks.saveProductProcessWorkflowDraft).toHaveBeenCalledTimes(1);
      expect(apiMocks.publishAndActivateProductProcessWorkflow).toHaveBeenCalledTimes(1);
    } finally {
      vi.useRealTimers();
    }
  });

  it('refreshes a repaired revision identity after preflight and publishes with the new lock', async () => {
    const stale = definition('PT-A', 'DRAFT', 1, 43);
    stale.lockVersion = 170;
    stale.revisionId = 164;
    stale.revisionHash = 'legacy-roundtrip-hash';
    const repaired = structuredClone(stale);
    repaired.lockVersion = 171;
    repaired.revisionId = 165;
    repaired.revisionHash = 'numeric-canonical-hash';
    apiMocks.getProductProcessWorkflow
      .mockResolvedValueOnce({ success: true, data: stale })
      .mockResolvedValueOnce({ success: true, data: repaired });
    apiMocks.getWorkflowBomSyncPreflight.mockResolvedValue({
      success: true,
      data: {
        ...workflowBomPreflight('AUTO_MIGRATABLE'),
        targetWorkflowRevisionId: 165,
      },
    });

    const wrapper = mountEditor();
    await flushPromises();
    await (wrapper.vm as unknown as {
      publishWorkflow: () => Promise<void>;
    }).publishWorkflow();
    await flushPromises();

    expect(apiMocks.publishAndActivateProductProcessWorkflow)
      .toHaveBeenCalledWith('F006', 'PT-A', expect.objectContaining({
        lockVersion: 171,
        revisionId: 165,
        revisionHash: 'numeric-canonical-hash',
        definitionVersion: 1,
      }));
  });

  it('stops publishing when the authoritative graph changes during preflight refresh', async () => {
    const initial = definition('PT-A', 'DRAFT', 1, 43);
    initial.lockVersion = 170;
    initial.revisionId = 164;
    const changed = structuredClone(initial);
    changed.lockVersion = 171;
    changed.revisionId = 165;
    changed.revisionHash = 'new-content-hash';
    changed.nodes[1].position.x = 420;
    apiMocks.getProductProcessWorkflow
      .mockResolvedValueOnce({ success: true, data: initial })
      .mockResolvedValueOnce({ success: true, data: changed });

    const wrapper = mountEditor();
    await flushPromises();
    const vm = wrapper.vm as unknown as {
      definition: ProductProcessWorkflowDefinition;
      publishWorkflow: () => Promise<void>;
    };
    await vm.publishWorkflow();
    await flushPromises();

    expect(apiMocks.publishAndActivateProductProcessWorkflow).not.toHaveBeenCalled();
    expect(vm.definition.revisionId).toBe(165);
    expect(vm.definition.nodes[1].position.x).toBe(420);
  });

  it('refreshes preflight without retrying mutation when BOM changes after the first check', async () => {
    apiMocks.getWorkflowBomSyncPreflight
      .mockResolvedValueOnce({ success: true, data: workflowBomPreflight('READY') })
      .mockResolvedValueOnce({
        success: true,
        data: workflowBomPreflight('CONFLICT', [{
          code: 'BOM_WORKFLOW_UPGRADE_UNIT_INCOMPATIBLE',
          materialTypeId: 'RAW',
          materialName: 'Raw',
          processNodeId: 'process-a',
          field: 'unit',
          message: 'BOM 单位与目标工艺投入单位不兼容',
          action: '请统一计量单位',
        }]),
      });
    apiMocks.publishAndActivateProductProcessWorkflow.mockRejectedValue({
      status: 409,
      code: 'WORKFLOW_BOM_SYNC_CONFLICT',
    });
    const wrapper = mountEditor();
    await flushPromises();
    const vm = wrapper.vm as unknown as {
      workflowBomSyncBlocked: boolean;
      workflowBomSyncIssues: Array<{ code: string }>;
      publishWorkflow: () => Promise<void>;
    };

    await vm.publishWorkflow();
    await flushPromises();

    expect(apiMocks.publishAndActivateProductProcessWorkflow).toHaveBeenCalledTimes(1);
    expect(apiMocks.getWorkflowBomSyncPreflight).toHaveBeenCalledTimes(2);
    expect(vm.workflowBomSyncBlocked).toBe(true);
    expect(vm.workflowBomSyncIssues[0]?.code).toBe('BOM_WORKFLOW_UPGRADE_UNIT_INCOMPATIBLE');
  });

  it('prevents a second publish while the confirmation dialog is pending', async () => {
    const confirmation = deferred<'confirm'>();
    vi.spyOn(ElMessageBox, 'confirm').mockReturnValueOnce(confirmation.promise as never);
    const wrapper = mountEditor();
    await flushPromises();
    const vm = wrapper.vm as unknown as {
      publishDisabledReason: string;
      publishWorkflow: () => Promise<void>;
    };

    const firstPublish = vm.publishWorkflow();
    await flushPromises();
    expect(vm.publishDisabledReason).toContain('正在发布 Workflow');
    await vm.publishWorkflow();
    expect(ElMessageBox.confirm).toHaveBeenCalledTimes(1);
    expect(apiMocks.publishAndActivateProductProcessWorkflow).not.toHaveBeenCalled();

    confirmation.resolve('confirm');
    await firstPublish;
    await flushPromises();
    expect(apiMocks.publishAndActivateProductProcessWorkflow).toHaveBeenCalledTimes(1);
  });

  it('treats no activation as normal and ignores a stale activation response after product switch', async () => {
    const staleA = deferred<{ success: true; data: ProductProcessWorkflowActivation | null }>();
    apiMocks.getProductProcessWorkflow.mockImplementation(
      (_factoryId: string, productTypeId: string) => Promise.resolve({
        success: true,
        data: definition(productTypeId, 'PUBLISHED', productTypeId === 'PT-A' ? 3 : 4,
          productTypeId === 'PT-A' ? 43 : 44),
      }),
    );
    apiMocks.getProductProcessWorkflowActivation.mockImplementation(
      (_factoryId: string, productTypeId: string) => productTypeId === 'PT-A'
        ? staleA.promise
        : Promise.resolve({ success: true, data: activation('PT-B', 44, 4) }),
    );
    const wrapper = mountEditor();
    await flushPromises();

    await wrapper.setProps({ productTypeId: 'PT-B', productName: 'Product B' });
    await flushPromises();
    staleA.resolve({ success: true, data: activation('PT-A', 43, 3) });
    await flushPromises();

    expect(wrapper.get('[data-testid="activation-status"]').text()).toContain('已启用 v4');
    expect(wrapper.get('[data-testid="activation-status"]').text()).not.toContain('v3');
  });

  it('prefers the backend 409 response.data.message over an Axios generic message', async () => {
    apiMocks.getProductProcessWorkflow.mockResolvedValue({
      success: true,
      data: definition('PT-A', 'PUBLISHED', 1, 43),
    });
    apiMocks.getProductProcessWorkflowActivation.mockResolvedValue({
      success: true,
      data: activation('PT-A', 44, 1),
    });
    apiMocks.deactivateProductProcessWorkflow.mockRejectedValue({
      status: 409,
      message: 'Request failed with status code 409',
      response: {
        status: 409,
        data: {
          message: 'Workflow 仍被运行中的生产批次引用',
          actionHint: '请先完成批次',
        },
      },
    });
    const errorMessage = vi.spyOn(ElMessage, 'error').mockImplementation(() => ({ close: vi.fn() }) as never);
    const wrapper = mountEditor();
    await flushPromises();
    await (wrapper.vm as unknown as { deactivateWorkflow: () => Promise<void> }).deactivateWorkflow();
    await flushPromises();

    expect(errorMessage).toHaveBeenCalledWith('Workflow 仍被运行中的生产批次引用（请先完成批次）');
  });

  it('keeps published workflow read-only when a broad unit-review marker is stale', async () => {
    const stale = definition('PT-A', 'PUBLISHED', 4, 44);
    stale.unitReviewRequired = true;
    apiMocks.getProductProcessWorkflow.mockResolvedValue({ success: true, data: stale });

    const wrapper = mountEditor();
    await flushPromises();

    const vm = wrapper.vm as unknown as {
      definition: ProductProcessWorkflowDefinition;
      dirty: boolean;
    };
    expect(vm.definition.status).toBe('PUBLISHED');
    expect(vm.definition.version).toBe(4);
    expect(vm.dirty).toBe(false);
    expect(wrapper.find('.unit-review-alert').exists()).toBe(false);
    // 已发布版本仍保留只读的 Workflow AI 辅助入口；它不允许改写画布。
    expect(wrapper.find('[aria-label="Workflow AI 助手"]').exists()).toBe(true);
    expect(apiMocks.saveProductProcessWorkflowDraft).not.toHaveBeenCalled();
  });

  it('embeds the Workflow AI composer inside the canvas instead of adding a page footer', async () => {
    const wrapper = mountEditor();
    await flushPromises();

    const canvas = wrapper.get('.canvas-shell');
    const composer = canvas.get('[data-testid="workflow-ai-canvas-composer"]');

    expect(composer.element.parentElement).toBe(canvas.element);
    expect(composer.classes()).toContain('workflow-ai-dock');
    expect(wrapper.find('.workflow-ai-footer').exists()).toBe(false);
    expect(composer.find('#workflow-ai-composer').exists()).toBe(true);
  });

  // (移除) 旧「启用版本」独立按钮的 loading/generation 测试 —— #12a 已把启用并入发布,
  // 不再有独立启用按钮, 该 UI 路径不存在。发布→启用的一步行为由上面第一个测试覆盖。
});

function mountEditor(productTypeId = 'PT-A') {
  return shallowMount(ProductProcessWorkflowEditor, {
    global: {
      stubs: { WorkflowCompletenessBadge: false, WorkflowCompletenessList: false, ElAlert },
    },
    props: {
      factoryId: 'F006',
      productTypeId,
      productName: 'Product A',
      canWrite: true,
    },
  });
}

function productOption(id: string, unit = 'kg') {
  return { id, name: id, unit, productCategory: 'FINISHED_GOOD', isActive: true };
}

function workflowBomPreflight(
  classification: WorkflowBomSyncClassification,
  issues: WorkflowBomSyncIssue[] = [],
): WorkflowBomSyncPreflight {
  const blocked = classification === 'USER_INPUT_REQUIRED' || classification === 'CONFLICT';
  return {
    classification,
    activeBomVersion: 3,
    syncDraftVersion: classification === 'AUTO_MIGRATABLE' ? 4 : null,
    activeBomWorkflowRevisionId: 175,
    targetWorkflowRevisionId: 71,
    preservedItems: ['Raw', 'Box'],
    automaticMappings: classification === 'AUTO_MIGRATABLE'
      ? [{
        materialTypeId: 'RAW',
        materialName: 'Raw',
        fromNodeId: 'raw:old',
        toNodeId: 'raw',
        toProcessNodeId: 'process',
        toInputPortId: 'in',
        toEdgeId: 'e1',
      }]
      : [],
    missingItems: classification === 'USER_INPUT_REQUIRED' ? issues : [],
    conflicts: classification === 'CONFLICT' ? issues : [],
    canCompleteAutomatically: !blocked,
  };
}

function definition(
  productTypeId: string,
  status: 'DRAFT' | 'PUBLISHED',
  version: number,
  id: number,
): ProductProcessWorkflowDefinition {
  return {
    id,
    factoryId: 'F006',
    productTypeId,
    schemaVersion: 1,
    status,
    version,
    lockVersion: 0,
    revisionId: 71,
    revisionHash: 'revision-current',
    nodes: [{
      id: 'raw',
      kind: 'RAW_MATERIAL',
      position: { x: 16, y: 16 },
      data: { name: 'Raw', skuId: 'RAW', baseUnit: 'kg', bound: true },
    }, {
      id: 'process',
      kind: 'PROCESS',
      position: { x: 320, y: 16 },
      data: {
        workProcessId: 'CUT',
        processName: 'Cut',
        inputUnit: 'kg',
        outputUnit: 'kg',
        ports: [
          { id: 'in', direction: 'INPUT', materialNodeId: 'raw', materialKind: 'RAW_MATERIAL', unit: 'kg', ordinal: 0 },
          { id: 'out', direction: 'OUTPUT', materialNodeId: 'finished', materialKind: 'FINISHED_GOOD', unit: 'kg', ordinal: 0 },
        ],
        conversionRule: { mode: 'ACTUAL_WEIGHT' },
        reportingRequired: true,
      },
    }, {
      id: 'finished',
      kind: 'FINISHED_GOOD',
      position: { x: 640, y: 16 },
      data: { name: 'Finished', skuId: productTypeId, baseUnit: 'kg', bound: true },
    }],
    edges: [
      { id: 'e1', source: 'raw', sourceHandle: 'output', target: 'process', targetHandle: 'in' },
      { id: 'e2', source: 'process', sourceHandle: 'out', target: 'finished', targetHandle: 'input' },
    ],
    viewport: { x: 0, y: 0, zoom: 1 },
  };
}

function activation(
  productTypeId: string,
  activeWorkflowId: number,
  activeDefinitionVersion: number,
): ProductProcessWorkflowActivation {
  return {
    id: 91,
    factoryId: 'F006',
    productTypeId,
    activeWorkflowId,
    activeDefinitionVersion,
    enabled: true,
    activatedBy: 7001,
    activatedAt: '2026-07-11T12:00:00',
    lockVersion: 1,
  };
}

function deferred<T>() {
  let resolve!: (value: T) => void;
  const promise = new Promise<T>((resolvePromise) => { resolve = resolvePromise; });
  return { promise, resolve };
}
