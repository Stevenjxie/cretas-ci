import { shallowMount, flushPromises } from '@vue/test-utils';
import { afterEach, expect, it, vi } from 'vitest';
import { generateInsightsStream } from '@/api/smartbi/python-service';
import { loadLocaleModule } from '@/i18n';
import { useT } from '@/i18n-pilot/useT';
import AIInsightsStream from '../analysis/AIInsightsStream.vue';

afterEach(() => {
  vi.useRealTimers();
  vi.unstubAllGlobals();
  vi.restoreAllMocks();
});

it('shows a wait message at 10s despite raw chunks and removes it on the first parsed preview', async () => {
  await loadLocaleModule('smartbi');
  const { t } = useT();
  const panel = shallowMount(AIInsightsStream, {
    props: { enriching: true, visible: true, structuredInsight: null, rawAnalysis: '',
      cacheHint: '', formatAnalysis: text => text },
  });
  vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout', 'performance'] });
  const log = vi.spyOn(console, 'info').mockImplementation(() => {});
  let controller!: ReadableStreamDefaultController<Uint8Array>;
  const body = new ReadableStream<Uint8Array>({ start(c) { controller = c; } });
  vi.stubGlobal('fetch', async () => new Response(body));
  const send = (frame: string) => controller.enqueue(new TextEncoder().encode(frame + '\n\n'));
  const result = generateInsightsStream({
    data: [],
    onWaiting: waiting => { void panel.setProps({ waiting }); },
    onPreview: rawAnalysis => { void panel.setProps({ rawAnalysis }); },
  });
  const status = () => panel.find('[role="status"]');
  expect(status().exists()).toBe(false);
  await vi.advanceTimersByTimeAsync(9900);
  send('event: chunk\ndata: "insight"');
  send('event: preview\ndata: {"insights":[]}');
  await flushPromises();
  expect(status().exists()).toBe(false);
  await vi.advanceTimersByTimeAsync(100);
  expect(status().text()).toBe(t('smartbi.analysis.generating'));
  send('event: preview\ndata: {"insights":[{"text":"Sales increased."}]}');
  await flushPromises();
  expect(status().exists()).toBe(false);
  expect(panel.props('rawAnalysis')).toBe('Sales increased.');
  send('event: preview\ndata: {"insights":[{"text":"More detail."}]}');
  send('event: done\ndata: {"success":true}');
  controller.close();
  await result;
  expect(log.mock.calls.filter(([label]) => label === '[SSE] insights')).toEqual([
    ['[SSE] insights', { first_preview_ms: 10000 }],
  ]);
  panel.unmount();
});
