/**
 * 问数据「单一入口」(B355-S1B): 本厂开关 ai.upload_entry.enabled 打开时, 带已选上传表的提问
 * 走 Java 同一条流入口 POST /api/mobile/{factoryId}/ai-intents/execute/stream
 * (contractVersion + uploadId + sourceScope), 不再由前端直连 Python 上传问答。
 *
 * - 开关由 feature-config 的只读伪模块 `ai_upload_entry` 下发, 读取一律 `=== true`:
 *   读不到 / 失败 / 没有那一行 / 平台只读查看 都当关, 走旧路径。
 * - 事件: progress / chunk / data_source / charts / result / complete / error。
 *   `result` 或 `error` 是终态, 只认第一个; 终态之后的任何事件一律忽略;
 *   流结束时还没有终态 = 断开。
 */
import request, { get } from '../request';
import { languageHeader, requestLanguage } from '@/i18n/network';
import { factoryViewTokenForRequest } from '@/store/modules/platformFactoryContext';
import type { ChartConfig, AnalysisResult } from './common';
import type { IntentExecuteResponse } from './intent-chat';
import { degradedNotice, type ReplyHealth } from './degradedNotice';
import { parseSseFrame, splitSseFrames } from './sse';

export const UPLOAD_ENTRY_MODULE_ID = 'ai_upload_entry';
export const UPLOAD_ENTRY_CONTRACT_VERSION = 1;
export const UPLOAD_ANALYSIS_CODE = 'UPLOAD_ANALYSIS';

/** 从 feature-config 列表里取开关: 只有明确 `enabled === true` 才算开。 */
export function uploadEntryFromFeatureConfig(rows: unknown): boolean {
  if (!Array.isArray(rows)) return false;
  const row = rows.find((item) => item && typeof item === 'object'
    && (item as Record<string, unknown>).moduleId === UPLOAD_ENTRY_MODULE_ID) as Record<string, unknown> | undefined;
  const raw = (row?.uploadEntry ?? (row?.config as Record<string, unknown> | undefined)?.uploadEntry) as
    Record<string, unknown> | undefined;
  return raw?.enabled === true;
}

/** 当前工厂是否开了统一入口。任何失败都是 false (走旧路径), 不抛。 */
export async function getUploadEntryEnabled(factoryId: string | null | undefined): Promise<boolean> {
  if (!factoryId) return false;
  try {
    const response = await get<unknown>(`/${encodeURIComponent(factoryId)}/feature-config`, { _silent: true });
    return response?.success === true && uploadEntryFromFeatureConfig(response.data);
  } catch {
    return false;
  }
}

export interface UploadEntryCallbacks {
  onDegraded?: (notice: string) => void;
  onStatus?: (message: string) => void;
  onChunk?: (text: string) => void;
  onDataSource?: (info: { uploadId: number; label: string; autoSelected?: boolean }) => void;
  onCharts?: (charts: ChartConfig[]) => void;
  /** 终态: 上传分析成功 (result.resultData 是上传流的 done 载荷)。 */
  onDone?: (result: AnalysisResult) => void;
  /** 终态: 其余一切服务端回复 (失败 / 拒绝 / 选项失效 / 先问 / 系统能力答复), 原样交给界面。 */
  onOther?: (response: IntentExecuteResponse) => void;
  /** 终态: 传输失败或服务端 error 事件。 */
  onError?: (message: string) => void;
  /** 流结束时没有任何终态。 */
  onInterrupted?: () => void;
}

export interface UploadEntryRequest {
  userInput: string;
  sessionId?: string;
  uploadId: number;
  turnId?: string;
  /** 先问按钮点选: 原样带回按钮上的 intentCode (其后的 id 由服务端按会话重验)。 */
  intentCode?: string;
  /** 与 RN 同契约的澄清上下文 (clarificationSelection / clarificationCandidates / 按钮参数)。 */
  context?: Record<string, unknown>;
}

/** 请求体 (导出给测试逐字核对)。 */
export function buildUploadEntryBody(params: UploadEntryRequest): Record<string, unknown> {
  const body: Record<string, unknown> = {
    userInput: params.userInput,
    mode: 'READ',
    contractVersion: UPLOAD_ENTRY_CONTRACT_VERSION,
    uploadId: params.uploadId,
    sourceScope: 'current_upload',
  };
  if (params.sessionId) body.sessionId = params.sessionId;
  if (params.intentCode) body.intentCode = params.intentCode;
  if (params.context && Object.keys(params.context).length) body.context = params.context;
  return body;
}

function isUploadSuccess(res: IntentExecuteResponse): boolean {
  const status = String(res?.status || '').toUpperCase();
  return (status === 'COMPLETED' || status === 'SUCCESS')
    && res.intentCode === UPLOAD_ANALYSIS_CODE
    && !!res.resultData && typeof res.resultData === 'object';
}

export function streamUploadEntry(
  factoryId: string,
  params: UploadEntryRequest,
  callbacks: UploadEntryCallbacks,
): AbortController {
  const controller = new AbortController();
  let terminal = false;
  const finish = (fn: () => void) => {
    if (terminal) return;
    terminal = true;
    fn();
  };

  const dispatch = (event: string, raw: string) => {
    if (terminal) return;
    let data: unknown;
    try {
      data = raw === '' ? undefined : JSON.parse(raw);
    } catch {
      return;
    }
    if (event === 'result' || event === 'error' || event === 'complete') {
      const notice = degradedNotice(data as ReplyHealth);
      if (notice) callbacks.onDegraded?.(notice);
    }
    switch (event) {
      case 'progress': {
        const message = (data as { message?: unknown } | undefined)?.message;
        if (typeof message === 'string' && message) callbacks.onStatus?.(message);
        break;
      }
      case 'chunk':
        if (typeof data === 'string') callbacks.onChunk?.(data);
        break;
      case 'data_source':
        callbacks.onDataSource?.(data as { uploadId: number; label: string; autoSelected?: boolean });
        break;
      case 'charts':
        if (Array.isArray(data)) callbacks.onCharts?.(data as ChartConfig[]);
        break;
      case 'result': {
        const res = data as IntentExecuteResponse;
        if (isUploadSuccess(res)) finish(() => callbacks.onDone?.(res.resultData as unknown as AnalysisResult));
        else finish(() => callbacks.onOther?.(res));
        break;
      }
      case 'error': {
        const message = (data as { message?: unknown } | string | undefined);
        const text = typeof message === 'string' ? message
          : typeof message?.message === 'string' ? message.message : '';
        finish(() => callbacks.onError?.(text));
        break;
      }
      default:
        break; // meta / start / complete / ai_turn 等: 不是终态, 也不显示
    }
  };

  (async () => {
    try {
      const base = String(request.defaults.baseURL || '/api/mobile').replace(/\/$/, '');
      const url = `${base}/${encodeURIComponent(factoryId)}/ai-intents/execute/stream`;
      const headers: Record<string, string> = {
        'Content-Type': 'application/json',
        Accept: 'text/event-stream',
        'X-Client-Type': 'web',
        [languageHeader]: requestLanguage(),
      };
      const token = localStorage.getItem('cretas_access_token');
      if (token) headers.Authorization = `Bearer ${token}`;
      if (params.turnId) headers['X-AI-Client-Turn-Id'] = params.turnId;
      const response = await fetch(url, {
        method: 'POST',
        headers,
        credentials: 'include',
        body: JSON.stringify(buildUploadEntryBody(params)),
        signal: controller.signal,
      });
      if (!response.ok) {
        finish(() => callbacks.onError?.(`服务请求失败: ${response.status}`));
        return;
      }
      const reader = response.body?.getReader();
      if (!reader) {
        finish(() => callbacks.onError?.('浏览器不支持流式响应'));
        return;
      }
      const decoder = new TextDecoder();
      let buffer = '';
      while (true) {
        const { done, value } = await reader.read();
        if (controller.signal.aborted) return;
        if (done) break;
        const { frames, rest } = splitSseFrames(buffer + decoder.decode(value, { stream: true }));
        buffer = rest;
        for (const frame of frames) {
          const parsed = parseSseFrame(frame);
          if (parsed) dispatch(parsed.event, parsed.data);
        }
      }
      const tail = splitSseFrames(`${buffer}${decoder.decode()}\n\n`);
      for (const frame of tail.frames) {
        const parsed = parseSseFrame(frame);
        if (parsed) dispatch(parsed.event, parsed.data);
      }
      if (!terminal && !controller.signal.aborted) finish(() => callbacks.onInterrupted?.());
    } catch (error) {
      if (error instanceof DOMException && error.name === 'AbortError') return;
      finish(() => callbacks.onError?.(error instanceof Error ? error.message : '流式请求失败'));
    }
  })();

  return controller;
}

/** 平台只读查看账号不走统一入口 (它的写类 POST 被拦; 数据分析本来就不提供)。 */
export function uploadEntryBlockedForViewer(factoryId: string): boolean {
  try {
    return !!factoryViewTokenForRequest(
      `/api/mobile/${encodeURIComponent(factoryId)}/ai-intents/execute/stream`, 'POST');
  } catch {
    return true;
  }
}
