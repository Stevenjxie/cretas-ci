import { afterEach, describe, expect, it, vi } from 'vitest';

const getMock = vi.fn();
vi.mock('../../request', () => ({
  default: { defaults: { baseURL: '/api/mobile' } },
  get: (...args: unknown[]) => getMock(...args),
}));
vi.mock('@/store/modules/platformFactoryContext', () => ({
  factoryViewTokenForRequest: () => null,
}));

import {
  buildUploadEntryBody,
  getUploadEntryEnabled,
  streamUploadEntry,
  uploadEntryFromFeatureConfig,
  type UploadEntryCallbacks,
} from '../uploadEntry';

afterEach(() => {
  vi.unstubAllGlobals();
  getMock.mockReset();
});

const row = (value: unknown) => ({ moduleId: 'ai_upload_entry', uploadEntry: { enabled: value } });

describe('uploadEntryFromFeatureConfig: 只有明确 true 才算开', () => {
  it('true -> 开; config 内同 key 也认', () => {
    expect(uploadEntryFromFeatureConfig([row(true)])).toBe(true);
    expect(uploadEntryFromFeatureConfig([{ moduleId: 'ai_upload_entry', config: { uploadEntry: { enabled: true } } }])).toBe(true);
  });
  it.each([
    ['字符串 true', [row('true')]],
    ['数字 1', [row(1)]],
    ['false', [row(false)]],
    ['没有这一行', [{ moduleId: 'secrecy' }]],
    ['非数组', { data: [] }],
    ['null', null],
  ])('%s -> 关', (_name, rows) => {
    expect(uploadEntryFromFeatureConfig(rows)).toBe(false);
  });
});

describe('getUploadEntryEnabled', () => {
  it('读到 true 才开; 读取失败 / success=false / 无厂号 都是关', async () => {
    getMock.mockResolvedValueOnce({ success: true, data: [row(true)] });
    await expect(getUploadEntryEnabled('F1')).resolves.toBe(true);
    expect(getMock).toHaveBeenCalledWith('/F1/feature-config', { _silent: true });
    getMock.mockRejectedValueOnce(new Error('boom'));
    await expect(getUploadEntryEnabled('F1')).resolves.toBe(false);
    getMock.mockResolvedValueOnce({ success: false, data: [row(true)] });
    await expect(getUploadEntryEnabled('F1')).resolves.toBe(false);
    await expect(getUploadEntryEnabled('')).resolves.toBe(false);
  });
});

describe('buildUploadEntryBody', () => {
  it('带 contractVersion + uploadId + sourceScope; 先问按钮多带 intentCode', () => {
    expect(buildUploadEntryBody({ userInput: '各产品销售额占比', sessionId: 's1', uploadId: 77 })).toEqual({
      userInput: '各产品销售额占比', mode: 'READ', contractVersion: 1, uploadId: 77,
      sourceScope: 'current_upload', sessionId: 's1',
    });
    expect(buildUploadEntryBody({ userInput: 'x', sessionId: 's1', uploadId: 77, intentCode: 'UPLOAD_ANALYSIS:77' }))
      .toMatchObject({ intentCode: 'UPLOAD_ANALYSIS:77', sessionId: 's1' });
  });
});

function sse(frames: string[]) {
  vi.stubGlobal('fetch', vi.fn(async () => new Response(new ReadableStream<Uint8Array>({
    start(controller) {
      for (const frame of frames) controller.enqueue(new TextEncoder().encode(frame));
      controller.close();
    },
  }))));
}
const ev = (name: string, data: unknown) => `event: ${name}\ndata: ${JSON.stringify(data)}\n\n`;

function run(frames: string[]) {
  sse(frames);
  const log: string[] = [];
  return new Promise<string[]>(resolve => {
    const done = () => setTimeout(() => resolve(log), 20);
    const callbacks: UploadEntryCallbacks = {
      onStatus: m => log.push(`status:${m}`),
      onChunk: t => log.push(`chunk:${t}`),
      onDataSource: i => log.push(`ds:${i.uploadId}`),
      onCharts: c => log.push(`charts:${c.length}`),
      onDone: r => { log.push(`done:${r.answer}`); done(); },
      onOther: r => { log.push(`other:${r.status}:${r.message}`); done(); },
      onError: m => { log.push(`error:${m}`); done(); },
      onInterrupted: () => { log.push('interrupted'); done(); },
    };
    streamUploadEntry('F1', { userInput: 'q', uploadId: 77, sessionId: 's' }, callbacks);
  });
}

const okResult = { status: 'COMPLETED', intentCode: 'UPLOAD_ANALYSIS', resultData: { success: true, answer: '完成' } };

describe('streamUploadEntry', () => {
  it('sends the client turn ID in the header without changing the request body', async () => {
    const params = { userInput: 'q', uploadId: 77, sessionId: 's', turnId: '12345678-abcd-4234-aaaa-123456789abc' };
    sse([ev('result', okResult)]);
    await new Promise<void>(resolve => {
      streamUploadEntry('F1', params, { onDone: () => resolve() });
    });
    const init = vi.mocked(fetch).mock.calls[0]?.[1];
    expect(new Headers(init?.headers).get('X-AI-Client-Turn-Id')).toBe(params.turnId);
    expect(JSON.parse(String(init?.body))).toEqual(buildUploadEntryBody(params));
  });

  it('POST 到 Java 流入口, 事件映射, 恰好一个终态 (result 后的 error/第二个 result 忽略)', async () => {
    const log = await run([
      ev('progress', { stage: 'upload_analysis', message: '正在分析' }),
      ev('data_source', { uploadId: 77, label: 'a.xlsx' }),
      ev('chunk', '第一块'),
      ev('charts', [{ type: 'bar' }]),
      ev('result', okResult),
      ev('result', { status: 'FAILED', message: '不应出现' }),
      ev('error', { message: '不应出现' }),
      ev('complete', { status: 'COMPLETED' }),
    ]);
    expect(log).toEqual(['status:正在分析', 'ds:77', 'chunk:第一块', 'charts:1', 'done:完成']);
    const [url, init] = vi.mocked(fetch).mock.calls[0]!;
    expect(String(url)).toBe('/api/mobile/F1/ai-intents/execute/stream');
    expect(JSON.parse(String(init?.body))).toMatchObject({ contractVersion: 1, uploadId: 77, sourceScope: 'current_upload' });
  });

  it.each([
    ['上传分析失败', { status: 'FAILED', message: '表格分析中断了，没有得到完整结果，请重新提问。' }],
    ['选项失效', { status: 'FAILED', message: '上一轮的选择已失效，请重新提问。' }],
    ['无权/找不到表', { status: 'FAILED', message: '找不到这张表，或当前账号无权使用它。请重新选择表格。' }],
  ])('%s: 一个 other 终态, 服务端原话不改', async (_n, res) => {
    const log = await run([ev('chunk', '半截'), ev('result', res), ev('complete', {})]);
    expect(log).toEqual(['chunk:半截', `other:FAILED:${res.message}`]);
  });

  it('上传成功但 intentCode 不是上传分析 -> other, 不当 done', async () => {
    const log = await run([ev('result', { ...okResult, intentCode: 'SOME_SYSTEM_INTENT', message: '系统答复' })]);
    expect(log).toEqual(['other:COMPLETED:系统答复']);
  });

  it('没有终态就断流 = interrupted (complete 也不算终态)', async () => {
    expect(await run([ev('chunk', '半截')])).toEqual(['chunk:半截', 'interrupted']);
    expect(await run([ev('chunk', '半截'), ev('complete', {})])).toEqual(['chunk:半截', 'interrupted']);
  });

  it('error 事件 / HTTP 失败 各一个 error 终态', async () => {
    expect(await run([ev('error', { message: '服务暂不可用' })])).toEqual(['error:服务暂不可用']);
    vi.stubGlobal('fetch', vi.fn(async () => new Response('x', { status: 500 })));
    const log: string[] = [];
    await new Promise<void>(resolve => {
      streamUploadEntry('F1', { userInput: 'q', uploadId: 1 }, {
        onError: m => { log.push(m); resolve(); },
        onOther: () => log.push('other'),
      });
    });
    expect(log).toEqual(['服务请求失败: 500']);
  });
});
