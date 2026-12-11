/**
 * 数据页「问 AI」上下文登记 (B525, 2026-11-28)。
 *
 * 每个数据页只调一次 `usePageAiContexts(标题, 图表上下文)`，把自己页面上正在展示的数字摘要交出来；
 * 抽屉、按钮、对话面板由外层 `PageAiChatHost` 统一提供 (路由层 fixedBiRoute / withPageAiChat 包好)，
 * 页面里不复制任何对话 UI。对话本身仍是 AnalysisChatPanel → 统一意图入口 (executeIntent)，这里不加任何句子规则。
 *
 * 多页签容器 (如「生产分析」) 用 `providePageAiScope(() => 当前页签 === 本页签)` 包住每个页签：
 * 懒加载的页签切走后仍挂着，只有当前页签的上下文会交给 AI。
 */
import {
  computed, inject, onBeforeUnmount, provide, shallowReactive, toValue,
  type ComputedRef, type InjectionKey, type MaybeRefOrGetter,
} from 'vue';
import type { AnalysisChartContext } from './analysisBullets';

export interface PageAiRegistration {
  pageTitle: () => string;
  contexts: () => AnalysisChartContext[];
  enabled: () => boolean;
  /** 页面自带对话时 (黑湖固定看板)：点统一的「问 AI」按钮改为调用它，而不是打开通用抽屉。 */
  onAsk?: () => void;
}

export interface PageAiRegistry {
  register(entry: PageAiRegistration): () => void;
}

export interface PageAiActive {
  pageTitle: string;
  contexts: AnalysisChartContext[];
  onAsk?: () => void;
}

export const pageAiRegistryKey: InjectionKey<PageAiRegistry> = Symbol('pageAiRegistry');

/** Host side: owns the registrations and exposes the merged, currently enabled page. */
export function createPageAiRegistry(): { registry: PageAiRegistry; active: ComputedRef<PageAiActive | null> } {
  const entries = shallowReactive(new Map<number, PageAiRegistration>());
  let nextId = 0;
  const registry: PageAiRegistry = {
    register(entry) {
      const id = ++nextId;
      entries.set(id, entry);
      return () => { entries.delete(id); };
    },
  };
  const active = computed<PageAiActive | null>(() => {
    const enabled = [...entries.values()].filter((entry) => entry.enabled());
    if (!enabled.length) return null;
    // 同时有多份 (少见：一个页签里嵌了两个数据组件) 时合并；key 加序号避免两份图表 key 撞名。
    const contexts = enabled.length === 1
      ? enabled[0].contexts()
      : enabled.flatMap((entry, i) => entry.contexts().map((c) => ({ ...c, key: `${i}:${c.key}` })));
    const last = enabled[enabled.length - 1];
    return { pageTitle: last.pageTitle(), contexts, onAsk: last.onAsk };
  });
  return { registry, active };
}

export function providePageAiRegistry(): ComputedRef<PageAiActive | null> {
  const { registry, active } = createPageAiRegistry();
  provide(pageAiRegistryKey, registry);
  return active;
}

/** Tab container side: children register through this scope and only count while `isActive` is true. */
export function providePageAiScope(isActive: MaybeRefOrGetter<boolean>): void {
  const parent = inject(pageAiRegistryKey, null);
  if (!parent) return;
  provide(pageAiRegistryKey, {
    register: (entry) => parent.register({ ...entry, enabled: () => toValue(isActive) && entry.enabled() }),
  });
}

/**
 * Page side. No host above (e.g. the page is embedded somewhere without the drawer) → silent no-op;
 * the page itself never renders chat UI.
 */
export function usePageAiContexts(
  pageTitle: MaybeRefOrGetter<string>,
  contexts: MaybeRefOrGetter<AnalysisChartContext[]>,
  options: { enabled?: MaybeRefOrGetter<boolean>; onAsk?: () => void } = {},
): void {
  const registry = inject(pageAiRegistryKey, null);
  if (!registry) return;
  const off = registry.register({
    pageTitle: () => toValue(pageTitle),
    contexts: () => toValue(contexts),
    enabled: () => (options.enabled === undefined ? true : toValue(options.enabled)),
    onAsk: options.onAsk,
  });
  onBeforeUnmount(off);
}

/**
 * Locale-free number for AI context text (no grouping separators, at most `digits` decimals).
 * The context is model input, not UI copy, so it must not switch to 1.234,5 under it-IT.
 */
export function plainNumber(value: number, digits = 2): string {
  const n = Number(value);
  if (!Number.isFinite(n)) return String(value);
  return String(Number(n.toFixed(digits)));
}

/** Bounded one-line summary of table rows for a context (keeps page_context under the panel's 1900-char cap). */
export function summarizeRows<T>(
  rows: readonly T[] | null | undefined,
  describe: (row: T) => string,
  limit = 12,
): string {
  const list = rows ?? [];
  if (!list.length) return '';
  const shown = list.slice(0, limit).map(describe).filter(Boolean).join('；');
  return list.length > limit ? `${shown}；…共 ${list.length} 条，仅列前 ${limit} 条` : shown;
}
