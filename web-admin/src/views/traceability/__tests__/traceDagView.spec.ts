import { mount } from '@vue/test-utils';
import { nextTick } from 'vue';
import { describe, expect, it, vi } from 'vitest';
import { useVueFlow } from '@vue-flow/core';
import { loadLocaleModule } from '@/i18n';
import TraceDagView from '../TraceDagView.vue';
import { buildTraceGraph, chainOf, dagFitZoom, DAG_FONT, DAG_MIN_ZOOM, DAG_MAX_ZOOM, DAG_NODE_H, DAG_NODE_W } from '../traceGraph';
import { baseTrace, cattleNode, SEASONING_NODE, sixCattleTrace } from './fixtures';
import type { FullTraceResponse, LineageNode, ShipmentInfo } from '@/api/traceability';

await loadLocaleModule('production');

/** 多上游(2 原料) + 2 道工序 + 2 张出货(同客户 + 另一客户) + 下游批次 + 深层(depth 2)节点。 */
function richTrace(): FullTraceResponse {
  return baseTrace({
    processingStages: [
      { stageType: 'CUTTING', stageName: '分割', stageOrder: 1, operatorName: '张三' },
      { stageType: 'PACK', stageName: '包装', stageOrder: 2 },
    ],
    shipments: [
      { shipmentNumber: 'SH-1', shipmentDate: null, customerName: '某超市', status: 'delivered', quantity: 60, unit: 'kg' },
      { shipmentNumber: 'SH-2', shipmentDate: null, customerName: '某超市', status: 'shipped', quantity: 40, unit: 'kg' },
      { shipmentNumber: 'SH-3', shipmentDate: null, customerName: '', status: 'pending' },
    ],
    lineage: {
      rootType: 'PRODUCTION_BATCH',
      rootId: 'pb-1',
      ancestors: [
        { depth: 1, nodes: [cattleNode(1), cattleNode(2)] },
        { depth: 2, nodes: [SEASONING_NODE] },
      ],
      descendants: [
        { depth: 1, nodes: [{ nodeType: 'FINISHED_BATCH', nodeId: 'fb-1', batchNumber: 'FB-1', name: '成品A', quantity: 10, unit: 'kg', resolved: true }] },
      ],
      maxDepth: 2,
      nodeCount: 4,
    },
  });
}

describe('buildTraceGraph 边组装', () => {
  it('图中原料、本批次、下游、出货和工序的公斤数统一保留两位小数和单位前空格', () => {
    const trace = richTrace();
    trace.production = { ...trace.production, quantity: 160, unit: 'kg' };
    trace.processingStages = [{
      stageType: 'PROCESS', stageOrder: 1, inputWeight: 200, inputUnit: ' KG ',
      outputWeight: 187.642, outputUnit: 'kg',
    }];
    trace.materials = [];
    const graph = buildTraceGraph(trace);
    const line = (id: string, label: string) => graph.nodes.find(node => node.id === id)
      ?.lines.find(row => row.label === label)?.value;
    const firstMaterial = trace.lineage!.ancestors.find(group => group.depth === 1)!.nodes[0];
    expect(line('up:1:MATERIAL_BATCH:mb-1', '数量')).toBe(`${firstMaterial.quantity!.toFixed(2)} kg`);
    expect(line('root', '数量')).toBe('160.00 kg');
    expect(line('down:1:FINISHED_BATCH:fb-1', '数量')).toBe('10.00 kg');
    expect(line('ship:SH-1', '数量')).toBe('60.00 kg');
    expect(line('stage:0', '投入→产出')).toBe('200.00 kg → 187.64 kg');
    expect(buildTraceGraph(baseTrace({ production: { ...trace.production, quantity: 640, unit: '盒' } }))
      .nodes.find(node => node.kind === 'root')?.lines[1].value).toBe('640 盒');
  });

  it('多上游: 每个一跳原料都连到第一道工序, 工序串成链, 末道工序连本批次', () => {
    const g = buildTraceGraph(richTrace());
    const ids = new Set(g.edges.map((e) => `${e.source}>${e.target}`));
    expect(ids.has('up:1:MATERIAL_BATCH:mb-1>stage:0')).toBe(true);
    expect(ids.has('up:1:MATERIAL_BATCH:mb-2>stage:0')).toBe(true);
    expect(ids.has('stage:0>stage:1')).toBe(true);
    expect(ids.has('stage:1>root')).toBe(true);
  });
  it('多下游: 本批次连质检、下游批次、每张出货; 同名客户合并为一个节点', () => {
    const g = buildTraceGraph(richTrace());
    const ids = new Set(g.edges.map((e) => `${e.source}>${e.target}`));
    expect(ids.has('root>ship:SH-1')).toBe(true);
    expect(ids.has('root>ship:SH-2')).toBe(true);
    expect(ids.has('root>down:1:FINISHED_BATCH:fb-1')).toBe(true);
    expect([...ids].some((i) => i.startsWith('root>qc:'))).toBe(true);
    expect(g.nodes.filter((n) => n.kind === 'customer')).toHaveLength(2);
    expect(ids.has('ship:SH-1>cust:某超市')).toBe(true);
    expect(ids.has('ship:SH-2>cust:某超市')).toBe(true);
  });
  it('深层(depth≥2)节点不连线并标明未记录连线, 不编造边', () => {
    const g = buildTraceGraph(richTrace());
    const deep = g.nodes.find((n) => n.id.startsWith('up:2:'))!;
    expect(deep.linked).toBe(false);
    expect(deep.statusText).toContain('具体连线未记录');
    expect(g.edges.some((e) => e.source === deep.id || e.target === deep.id)).toBe(false);
  });
  it('缺数据节点显示「未记录」而不是空白或 0', () => {
    const g = buildTraceGraph(richTrace());
    const noCust = g.nodes.find((n) => n.id === 'cust:__missing__')!;
    expect(noCust.title).toBe('未记录');
    const stage2 = g.nodes.find((n) => n.id === 'stage:1')!;
    expect(stage2.lines.find((l) => l.label === '操作员')!.value).toBe('未记录');
    expect(stage2.lines.find((l) => l.label === '投入→产出')!.value).toBe('未记录');
    const ship3 = g.nodes.find((n) => n.id === 'ship:SH-3')!;
    expect(ship3.lines.find((l) => l.label === '数量')!.value).toBe('未记录');
  });
  it('chainOf 同时给出上游与下游整条链, 不含旁支', () => {
    const g = buildTraceGraph(richTrace());
    const c = chainOf(g, 'stage:0');
    expect(c.nodes.has('up:1:MATERIAL_BATCH:mb-1')).toBe(true);
    expect(c.nodes.has('root')).toBe(true);
    expect(c.nodes.has('cust:某超市')).toBe(true);
    const c2 = chainOf(g, 'ship:SH-1');
    expect(c2.nodes.has('ship:SH-2')).toBe(false);
    expect(c2.nodes.has('up:1:MATERIAL_BATCH:mb-2')).toBe(true);
  });
});

async function mountDag(trace: FullTraceResponse) {
  const wrapper = mount(TraceDagView, { props: { trace }, attachTo: document.body });
  await nextTick();
  await new Promise((r) => setTimeout(r, 30));
  await nextTick();
  return wrapper;
}

const legacyShipment: ShipmentInfo = {
  shipmentNumber: 'DLV-20261118-001',
  shipmentDate: '2026-11-18',
  customerName: 'Legacy customer',
  trackingNumber: 'LEGACY-TRACKING',
  status: 'delivered',
};
const lineageChild: LineageNode = {
  nodeType: 'SHIPMENT_RECORD',
  nodeId: 'shipment-1',
  batchNumber: 'DLV-20261118-001-01',
  name: 'Lineage customer',
  quantity: 12,
  unit: 'kg',
  resolved: true,
};

function shipmentTrace(shipments: ShipmentInfo[], nodes: LineageNode[], depth = 1): FullTraceResponse {
  return baseTrace({
    shipments,
    qualityInspections: [],
    lineage: {
      rootType: 'PRODUCTION_BATCH',
      rootId: 'pb-1',
      ancestors: [],
      descendants: [{ depth, nodes }],
      maxDepth: depth,
      nodeCount: nodes.length,
    },
  });
}

describe('TraceDagView 挂载', () => {
  it.each([
    { scenario: 'legacy only', legacy: [legacyShipment], lineage: [], expectedNumbers: ['DLV-20261118-001'] },
    { scenario: 'lineage only', legacy: [], lineage: [lineageChild], expectedNumbers: ['DLV-20261118-001-01'] },
    { scenario: 'legacy parent and lineage child', legacy: [legacyShipment], lineage: [lineageChild], expectedNumbers: ['DLV-20261118-001-01'] },
    {
      scenario: 'same number plus unrelated legacy shipment',
      legacy: [{ ...legacyShipment, shipmentNumber: 'DLV-20261118-001-01' }, { ...legacyShipment, shipmentNumber: 'DLV-20261118-002' }],
      lineage: [lineageChild, lineageChild],
      expectedNumbers: ['DLV-20261118-001-01', 'DLV-20261118-002'],
    },
    {
      scenario: 'multiple children of one legacy parent',
      legacy: [legacyShipment],
      lineage: [lineageChild, { ...lineageChild, nodeId: 'shipment-2', batchNumber: 'DLV-20261118-001-02' }],
      expectedNumbers: ['DLV-20261118-001-01', 'DLV-20261118-001-02'],
    },
  ])('renders shipment numbers from $scenario', async ({ legacy, lineage, expectedNumbers }) => {
    const w = await mountDag(shipmentTrace(legacy, lineage));
    try {
      const nodes = w.findAll('[data-kind="shipment"]');
      expect(nodes).toHaveLength(expectedNumbers.length);
      expect(nodes.map(node => node.get('[data-testid="dag-node-title"]').text())).toEqual(expectedNumbers);
    } finally {
      w.unmount();
    }
  });

  it('keeps lineage quantity and customer without copying parent tracking or inventing a root edge', () => {
    const graph = buildTraceGraph(shipmentTrace([legacyShipment], [lineageChild], 2));
    const shipment = graph.nodes.find(node => node.kind === 'shipment')!;
    expect(shipment.lines.map(line => line.value)).toEqual(['12.00 kg', '未记录']);
    expect(shipment.linked).toBe(false);
    expect(graph.edges).not.toContainEqual(expect.objectContaining({ source: 'root', target: shipment.id }));
    expect(graph.edges).toContainEqual(expect.objectContaining({ source: shipment.id, target: 'cust:Lineage customer' }));
    expect(graph.columns).not.toContain('下游批次');
  });

  it('真渲染节点与连线 (正查+反查在同一张图)', async () => {
    const trace = richTrace();
    const g = buildTraceGraph(trace);
    const w = await mountDag(trace);
    expect(w.findAll('.vue-flow__node')).toHaveLength(g.nodes.length);
    expect(w.findAll('.vue-flow__edge')).toHaveLength(g.edges.length);
    expect(w.text()).toContain('MB-2026-001');
    expect(w.text()).toContain('SH-1');
    expect(w.text()).toContain('某超市');
  });

  it('点击节点: 高亮上下游链路、旁支变淡, 详情里显示链路规模; 再点取消', async () => {
    const w = await mountDag(richTrace());
    await w.get('[data-node-id="ship:SH-1"]').trigger('click');
    expect(w.get('[data-node-id="ship:SH-1"]').attributes('data-state')).toBe('selected');
    expect(w.get('[data-node-id="up:1:MATERIAL_BATCH:mb-1"]').attributes('data-state')).toBe('chain'); // 反查
    expect(w.get('[data-node-id="cust:某超市"]').attributes('data-state')).toBe('chain'); // 正查
    expect(w.get('[data-node-id="ship:SH-2"]').attributes('data-state')).toBe('dim');
    expect(w.get('[data-testid="trace-dag-detail"]').text()).toContain('SH-1');
    expect(w.get('[data-testid="trace-dag-chain-summary"]').text()).toMatch(/上游 \d+ 个节点，下游 1 个节点/);
    await w.get('[data-node-id="ship:SH-1"]').trigger('click');
    expect(w.find('[data-testid="trace-dag-detail"]').exists()).toBe(false);
    expect(w.get('[data-node-id="ship:SH-2"]').attributes('data-state')).toBe('normal');
  });

  it('未连线的深层节点点开说明原因, 且只高亮它自己', async () => {
    const w = await mountDag(richTrace());
    const deep = w.get('[data-node-id^="up:2:"]');
    await deep.trigger('click');
    expect(w.find('[data-testid="trace-dag-unlinked"]').exists()).toBe(true);
    expect(w.get('[data-node-id="root"]').attributes('data-state')).toBe('dim');
  });

  it('带个体的原料可跳个体抽屉; 本批次可跳投入产出; 无目标的节点没有按钮', async () => {
    const w = await mountDag(sixCattleTrace());
    await w.get('[data-node-id="up:1:MATERIAL_BATCH:mb-1"]').trigger('click');
    await w.get('[data-testid="trace-dag-action"]').trigger('click');
    expect(w.emitted('open-individual')![0]).toEqual(['si-1']);
    await w.get('[data-node-id="root"]').trigger('click');
    await w.get('[data-testid="trace-dag-action"]').trigger('click');
    expect(w.emitted('open-evidence')).toHaveLength(1);
    await w.get('[data-node-id="stage:0"]').trigger('click');
    expect(w.find('[data-testid="trace-dag-action"]').exists()).toBe(false);
  });
});

const UUID_QC = '11111111-2222-3333-4444-823d7330abcd';
function qcTrace(): FullTraceResponse {
  return baseTrace({
    qualityInspections: [
      { inspectionId: UUID_QC, inspectionDate: '2026-09-10T08:00:00', inspectorName: '李四', result: 'PASSED', passRate: 98 },
      { inspectionId: '99999999-0000-0000-0000-aaaabbbbcccc', inspectionDate: null, inspectorName: null, result: 'FAILED' },
    ],
  });
}

describe('BP-53 质检节点不显示内部短码', () => {
  it('图数据: 质检节点标题/要点里没有 inspectionId 片段, 显示「质检 + 结论」与批次号', () => {
    const g = buildTraceGraph(qcTrace());
    const qcs = g.nodes.filter((n) => n.kind === 'quality');
    expect(qcs).toHaveLength(2);
    for (const n of qcs) {
      const all = [n.title, n.statusText, ...n.lines.map((l) => `${l.label}${l.value}`)].join('|');
      expect(all).not.toMatch(/#[0-9a-f]{8}/i);
      expect(all).not.toContain('823d7330');
      expect(all).not.toContain('aaaabbbbcccc');
    }
    expect(qcs[0].title).toBe('质检 已通过');
    expect(qcs[1].title).toBe('质检 未通过');
    expect(qcs[0].lines.find((l) => l.label === '批次')!.value).toBe(buildTraceGraph(qcTrace()).nodes.find((n) => n.kind === 'root')!.title);
  });
  it('真渲染: 质检节点 DOM 文本不含短码', async () => {
    const w = await mountDag(qcTrace());
    const qc = w.findAll('[data-kind="quality"]');
    expect(qc).toHaveLength(2);
    for (const n of qc) expect(n.text()).not.toMatch(/#[0-9a-f]{8}/i);
    expect(qc[0].text()).toContain('质检 已通过');
  });
});

describe('BP-53 默认视图字号与要点', () => {
  it('在节点上完整展示长批次号、六位数量和投入产出数值', async () => {
    const batchNumber = 'DEMO-20261105-MB-001-3';
    const material = cattleNode(3, { batchNumber, quantity: 123456.78 });
    const trace = baseTrace({
      lineage: {
        rootType: 'PRODUCTION_BATCH', rootId: 'pb-1',
        ancestors: [{ depth: 1, nodes: [material] }], descendants: [], maxDepth: 1, nodeCount: 1,
      },
      processingStages: [{
        stageType: 'PACK', stageName: '包装', stageOrder: 1,
        inputWeight: 123456.78, inputUnit: 'kg', outputWeight: 654321.09, outputUnit: 'kg',
      }],
    });
    const w = await mountDag(trace);
    try {
      const upstream = w.get('[data-node-id="up:1:MATERIAL_BATCH:mb-3"]');
      const title = upstream.get('[data-testid="dag-node-title"]');
      const quantity = upstream.findAll('[data-testid="dag-node-line"]').find(row => row.text().startsWith('数量'))!.get('span:last-child');
      const stage = w.get('[data-node-id="stage:0"]');
      const weights = stage.findAll('[data-testid="dag-node-line"]').find(row => row.text().startsWith('投入→产出'))!.get('span:last-child');
      for (const [field, expected] of [[title, batchNumber], [quantity, '123456.78 kg'], [weights, '123456.78 kg → 654321.09 kg']] as const) {
        expect(field.text()).toBe(expected);
        expect.soft(field.classes(), expected).not.toContain('truncate');
      }
    } finally {
      w.unmount();
    }
  });

  it('基准字号 × 最低缩放: 主标题 ≥14px, 次要信息 ≥12px', () => {
    expect(DAG_FONT.title * DAG_MIN_ZOOM).toBeGreaterThanOrEqual(14);
    expect(DAG_FONT.line * DAG_MIN_ZOOM).toBeGreaterThanOrEqual(12);
    expect(DAG_FONT.label * DAG_MIN_ZOOM).toBeGreaterThanOrEqual(12);
  });
  it('dagFitZoom 随容器宽度变化, 且被上下限夹住', () => {
    expect(dagFitZoom(300, 3000)).toBe(DAG_MIN_ZOOM);
    expect(dagFitZoom(10000, 1000)).toBe(DAG_MAX_ZOOM);
    const a = dagFitZoom(1500, 1700);
    const b = dagFitZoom(1700, 1700);
    expect(b).toBeGreaterThan(a);
    expect(dagFitZoom(0, 1000)).toBe(1);
  });
  it('真渲染: 节点上不点开就直接显示要点, 且字号来自基准常量', async () => {
    const w = await mountDag(richTrace());
    const stage = w.get('[data-node-id="stage:0"]');
    expect(stage.text()).toContain('分割');
    expect(stage.text()).toContain('张三');
    expect(stage.text()).toContain('投入→产出');
    const root = w.get('[data-node-id="root"]');
    expect(root.text()).toContain('PB-2026-001');
    expect(root.text()).toContain('数量');
    expect(root.attributes('data-state')).toBe('selected');
    expect(w.find('[data-testid="trace-dag-detail"]').exists()).toBe(false); // 初始高亮，不展开详情
    expect(stage.get('[data-testid="dag-node-title"]').attributes('style')).toContain(`font-size: ${DAG_FONT.title}px`);
    for (const l of stage.findAll('[data-testid="dag-node-line"]')) {
      expect(l.attributes('style')).toContain(`font-size: ${DAG_FONT.line}px`);
    }
  });
  it('画布高度随图高自适应 (内联样式, 非写死 460px)', async () => {
    const w = await mountDag(richTrace());
    const h = parseInt((w.get('[data-testid="trace-dag-canvas"]').element as HTMLElement).style.height, 10);
    expect(h).toBeGreaterThanOrEqual(360);
    expect(h).toBeLessThanOrEqual(720);
  });
});

describe('BP-54 默认缩放不低于可读下限', () => {
  it('15 节点追溯图折返：适应后每张卡都在固定栏下方的 1920×1080 视口内', async () => {
    const screenWidth = 1920;
    const canvasWidth = 1630;
    const screenHeight = 1080;
    const barBottom = 112;
    let canvasTop = 35;
    const shell = document.createElement('div');
    shell.className = 'app-main';
    shell.innerHTML = '<header class="app-header" style="position:sticky;top:0"></header><nav class="workspace-tabs" style="position:sticky;top:64px"></nav><main></main>';
    const [header, tabs, main] = shell.children;
    vi.spyOn(header, 'getBoundingClientRect').mockReturnValue(new DOMRect(0, 0, screenWidth, 64));
    vi.spyOn(tabs, 'getBoundingClientRect').mockReturnValue(new DOMRect(0, 64, screenWidth, 48));
    vi.stubGlobal('innerHeight', screenHeight);
    const width = vi.spyOn(HTMLElement.prototype, 'clientWidth', 'get').mockReturnValue(0);
    document.body.append(shell);
    const trace = richTrace();
    trace.lineage!.ancestors = [{ depth: 1, nodes: [1, 2, 3, 4].map(index => cattleNode(index)) }];
    trace.processingStages = Array.from({ length: 6 }, (_, index) => ({
      stageType: 'PROCESS', stageName: '工序', stageOrder: index + 1,
    }));
    trace.shipments = trace.shipments.slice(0, 1);
    const w = mount(TraceDagView, { props: { trace }, attachTo: main });
    vi.stubGlobal('scrollBy', ({ top = 0 }: ScrollToOptions) => { canvasTop -= top; });
    try {
      const canvas = w.get<HTMLElement>('[data-testid="trace-dag-canvas"]').element;
      const canvasBounds = () => new DOMRect(screenWidth - canvasWidth, canvasTop, canvasWidth, parseFloat(canvas.style.height));
      vi.spyOn(canvas, 'getBoundingClientRect').mockImplementation(canvasBounds);
      Object.defineProperty(canvas, 'clientHeight', { get: () => canvasBounds().height });
      const legend = w.get<HTMLElement>('[data-testid="trace-dag-columns"]').element;
      vi.spyOn(legend, 'getBoundingClientRect').mockImplementation(() => new DOMRect(0, canvasTop, screenWidth, 0));
      await nextTick();
      const flow = useVueFlow('trace-dag-flow');
      expect(w.get('[data-node-id="root"]').attributes('data-state')).toBe('selected');
      await flow.setViewport({ x: 260, y: 72, zoom: 1.3 });
      width.mockReturnValue(canvasWidth);
      canvasTop = 35;
      await w.get('[data-testid="trace-dag-fit"]').trigger('click');
      await vi.waitFor(() => {
        const bounds = canvasBounds();
        expect(bounds.top).toBe(barBottom + 12);
        const viewport = flow.viewport.value;
        const rendered = w.findAll('[data-node-id]');
        expect(rendered).toHaveLength(15);
        expect(viewport.zoom).toBeGreaterThanOrEqual(DAG_MIN_ZOOM);
        expect(parseFloat(w.get<HTMLElement>('.vue-flow').element.style.minWidth)).toBeLessThanOrEqual(bounds.width);
        expect(flow.edges.value.some(edge => edge.sourceHandle === 'turn-out' && edge.targetHandle === 'turn-in')).toBe(true);
        for (const node of rendered) {
          const { x, y } = flow.findNode(node.attributes('data-node-id'))!.computedPosition;
          const left = bounds.left + viewport.x + x * viewport.zoom;
          const top = bounds.top + viewport.y + y * viewport.zoom;
          expect(top, node.attributes('data-node-id')).toBeGreaterThanOrEqual(Math.max(barBottom, bounds.top));
          expect(top + DAG_NODE_H * viewport.zoom).toBeLessThanOrEqual(Math.min(screenHeight, bounds.bottom));
          expect(left).toBeGreaterThanOrEqual(bounds.left);
          expect(left + DAG_NODE_W * viewport.zoom).toBeLessThanOrEqual(bounds.right);
        }
      });
    } finally {
      w.unmount();
      shell.remove();
      width.mockRestore();
      vi.unstubAllGlobals();
    }
  });

  it('窄视口优先折返，适应后回到起点且保留可读缩放下限', async () => {
    const proto = HTMLElement.prototype;
    const orig = Object.getOwnPropertyDescriptor(proto, 'clientWidth');
    Object.defineProperty(proto, 'clientWidth', { configurable: true, get: () => 700 });
    try {
      const trace = sixCattleTrace();
      const g = buildTraceGraph(trace);
      const cols = Math.max(...g.nodes.map((n) => n.column)) + 1;
      // 整图适应缩放会远低于 0.5, 才说明这条用例真的在守下限
      expect((700 - 24) / (cols * 240 + (cols - 1) * 40)).toBeLessThan(0.5);
      const w = await mountDag(trace);
      const vp = useVueFlow('trace-dag-flow').viewport.value;
      expect(vp.zoom).toBeGreaterThanOrEqual(DAG_MIN_ZOOM);
      expect(vp.zoom * DAG_FONT.line).toBeGreaterThanOrEqual(11);
      expect(vp.x).toBe(12);
      // 手动缩到很小, 再点「适应」: 必须回到 ≥ 下限且在起点, 而不是整图缩到不可读
      const flow = useVueFlow('trace-dag-flow');
      await flow.setViewport({ x: 300, y: 5, zoom: 1.1 });
      const canvas = w.get<HTMLElement>('[data-testid="trace-dag-canvas"]').element;
      canvas.scrollLeft = 100;
      await w.get('[data-testid="trace-dag-fit"]').trigger('click');
      await nextTick();
      await new Promise((r) => setTimeout(r, 30));
      const after = flow.viewport.value;
      expect(after.zoom).toBeGreaterThanOrEqual(DAG_MIN_ZOOM);
      expect(after.x).toBe(12);
      expect(canvas.scrollLeft).toBe(0);
      const graph = w.get<HTMLElement>('.vue-flow').element;
      expect(parseFloat(graph.style.minWidth)).toBeLessThanOrEqual(canvas.clientWidth);
      w.unmount();
    } finally {
      if (orig) Object.defineProperty(proto, 'clientWidth', orig);
      else delete (proto as unknown as Record<string, unknown>).clientWidth;
    }
  });
});
