import { nextTick, ref, watchEffect } from 'vue';
import { afterEach, expect, it, vi } from 'vitest';
import type { ChartWithMeta, InsightResult } from '@/views/smart-bi/components/chartInsight';
import { fetchChartInsightStream } from '../chartInsightStream';

vi.mock('../common', () => ({ getPythonAuthHeaders: async () => ({}) }));
afterEach(() => vi.unstubAllGlobals());

const chart: ChartWithMeta = {
  chartType: 'line', datasetId: 42,
  meta: { xDim: 'date', domain: 'production', unit: 'KG' } as ChartWithMeta['meta'],
  config: { xAxis: { data: ['2026-12-01', '2026-12-02'] }, series: [{ data: [10, 12] }] },
};

it('pairs cold and warm requests and renders the warm preview before the final frame', async () => {
  const baseline = performance.now();
  const now = () => Number((performance.now() - baseline).toFixed(2));
  const records: Array<Record<string, number>> = [];
  const bodies: Array<BodyInit | null | undefined> = [];
  for (const cacheHit of [false, true]) {
    let controller!: ReadableStreamDefaultController<Uint8Array>;
    const timing = { request: -1, firstFrame: -1, parsed: -1, dom: -1, final: -1, completed: -1 };
    const transport = new ReadableStream<Uint8Array>({ start(stream) { controller = stream; } });
    const fetchMock = vi.fn(async (_url: string, init: RequestInit) => {
      timing.request = now();
      bodies.push(init.body);
      return new Response(transport, { headers: { 'content-type': 'text/event-stream' } });
    });
    vi.stubGlobal('fetch', fetchMock);
    const answer = ref<InsightResult>();
    const display = document.createElement('p');
    const stop = watchEffect(() => {
      if (!answer.value) return;
      display.textContent = answer.value.finding;
      if (timing.dom < 0) timing.dom = now();
    });
    const result = fetchChartInsightStream(chart, { canViewFinance: false }, 'FACTORY-FIXTURE', 'v1', preview => {
      timing.parsed = now();
      answer.value = preview;
    }, new AbortController().signal).then(value => { timing.completed = now(); return value; });
    await vi.waitFor(() => expect(fetchMock).toHaveBeenCalledOnce());
    const send = (event: string, data: InsightResult) => {
      controller.enqueue(new TextEncoder().encode(`event: ${event}\ndata: ${JSON.stringify({ success: true, data })}\n\n`));
    };
    const preview: InsightResult = { finding: 'Verified 12 KG', tier: 1, source: 'rules', cacheHit };
    timing.firstFrame = now();
    send('preview', preview);
    try {
      await vi.waitFor(() => expect(display.textContent).toBe(preview.finding));
      expect(answer.value?.cacheHit).toBe(cacheHit);
      expect(timing.completed).toBe(-1);
      expect(timing.dom).toBeGreaterThanOrEqual(timing.parsed);
      expect(timing.parsed).toBeGreaterThanOrEqual(timing.firstFrame);
    } finally {
      timing.final = now();
      send('final', { ...preview, tier: 2, source: cacheHit ? 'cache' : 'llm' });
      controller.close();
      stop();
    }
    expect(await result).toMatchObject({ finding: preview.finding, cacheHit });
    await nextTick();
    expect(timing.completed).toBeGreaterThanOrEqual(timing.final);
    records.push(timing);
  }
  expect(bodies).toHaveLength(2);
  expect(bodies[0]).toBe(bodies[1]);
  console.info('chart insight fixture timings (ms; cold, warm)', JSON.stringify(records));
});

it('reports a cancelled transport separately and emits no preview', async () => {
  const cancelled = new AbortController();
  const onPreview = vi.fn();
  const fetchMock = vi.fn(async (_url: string, { signal }: RequestInit) => new Response(
    new ReadableStream({ start(controller) {
      signal?.addEventListener('abort', () => controller.error(signal.reason), { once: true });
    } }), { headers: { 'content-type': 'text/event-stream' } },
  ));
  vi.stubGlobal('fetch', fetchMock);
  const settled = expect(fetchChartInsightStream(chart, { canViewFinance: false }, 'FACTORY-FIXTURE', 'v1', onPreview, cancelled.signal))
    .rejects.toMatchObject({ name: 'AbortError' });
  await vi.waitFor(() => expect(fetchMock).toHaveBeenCalledOnce());
  cancelled.abort();
  await settled;
  expect(onPreview).not.toHaveBeenCalled();
});
