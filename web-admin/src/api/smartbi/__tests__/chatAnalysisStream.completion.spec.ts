import { afterEach, expect, it, vi } from 'vitest';
import { chatAnalysisStream, type ChatStreamCallbacks } from '../analysis';

vi.mock('../common', async importOriginal => ({
  ...await importOriginal<typeof import('../common')>(),
  getPythonAuthHeaders: async () => ({}),
}));

const status = 'event: status\ndata: "正在分析"\n\n';
const chunk = 'event: chunk\ndata: "源表残片。"\n\n';
const done = 'event: done\ndata: {"success":true,"answer":"完成","charts":[]}';
const error = 'event: error\ndata: "失败"\n\n';

afterEach(() => vi.unstubAllGlobals());

it.each([
  { frames: [status], terminal: 'interrupted', chunk: false },
  { frames: [status, chunk.slice(0, 24), chunk.slice(24)], terminal: 'interrupted', chunk: true },
  { frames: [status, chunk, done], terminal: 'done', chunk: true },
  { frames: [status, error], terminal: 'error', chunk: false },
])('uses the fetch reader to finish the SSE request as $terminal', async ({ frames, terminal, chunk }) => {
  const transport = new ReadableStream<Uint8Array>({
    start(controller) {
      for (const frame of frames) controller.enqueue(new TextEncoder().encode(frame));
      controller.close();
    },
  });
  vi.stubGlobal('fetch', vi.fn(async () => new Response(transport)));
  const received: string[] = [];
  const outcome: Promise<string> = new Promise(resolve => {
    const callbacks: ChatStreamCallbacks = {
      onStatus: value => received.push(value),
      onChunk: value => received.push(value),
      onInterrupted: () => resolve('interrupted'),
      onDone: () => resolve('done'),
      onError: () => resolve('error'),
    };
    const templateCode = terminal === 'done' ? 'top_n_by_dim' : undefined;
    chatAnalysisStream({ query: '请概述源表记录。', turnId: 'stable-turn', templateCode }, callbacks);
  });
  await expect(outcome).resolves.toBe(terminal);
  expect(received).toEqual(chunk ? ['正在分析', '源表残片。'] : ['正在分析']);
  expect(fetch).toHaveBeenCalledWith(expect.stringContaining('/general-analysis-stream'),
    expect.objectContaining({ body: expect.stringContaining('"turn_id":"stable-turn"') }));
  const [, init] = vi.mocked(fetch).mock.calls[0]!;
  expect(JSON.parse(String(init?.body)).template_code).toBe(terminal === 'done' ? 'top_n_by_dim' : undefined);
});
