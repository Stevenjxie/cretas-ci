/**
 * Loads authenticated chart facts for one reactive chart. ChartInsightProvider
 * gives each chart in a list independent state and cancellation.
 */

import { ref, watch, type Ref } from 'vue';
import { fetchChartInsightStream } from '@/api/smartbi/chartInsightStream';
import { effectiveLocale } from '@/i18n/preferences';
import {
  chartFactRequest,
  fetchTier2Insight,
  hiddenChartMetric,
  type InsightResult,
  type ChartWithMeta,
  type UserPermissions,
} from '@/views/smart-bi/components/chartInsight';

// ============================================================
// Module-level 2-slot semaphore (Phase A cost guard)
// ============================================================

/** Maximum concurrent Tier2 requests allowed across all composable instances. */
const MAX_CONCURRENT_TIER2 = 2;

/** Current number of in-flight Tier2 requests. */
let _inflight = 0;

/** Queue of resolver callbacks waiting for a slot. */
const _queue: Array<() => void> = [];

/**
 * Acquire a semaphore slot. Resolves immediately when slot is available,
 * otherwise queues until an in-flight request releases.
 */
function acquireSlot(): Promise<void> {
  if (_inflight < MAX_CONCURRENT_TIER2) {
    _inflight++;
    return Promise.resolve();
  }
  return new Promise<void>((resolve) => {
    _queue.push(resolve);
  });
}

/**
 * Release a semaphore slot. If callers are queued, wake one immediately.
 */
function releaseSlot(): void {
  const next = _queue.shift();
  if (next) {
    // A queued caller gets the slot; inflight count stays the same.
    next();
  } else {
    _inflight--;
  }
}

// ============================================================
// Debounce helper (per-instance timer)
// ============================================================

function debouncePromise(ms: number): Promise<void> {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

/** Debounce delay in milliseconds (avoids rapid watch re-triggers). */
const DEBOUNCE_MS = 50;

// ============================================================
// Perms fail-safe helper
// ============================================================

/** Finance-hidden fallback when perms cannot be read safely. */
const PERMS_FALLBACK: UserPermissions = { canViewFinance: false };

function safePerms(perms: () => UserPermissions): UserPermissions {
  try {
    const p = perms();
    // If canViewFinance is not a boolean, fall back to safe default
    if (typeof p?.canViewFinance !== 'boolean') return PERMS_FALLBACK;
    return p;
  } catch {
    return PERMS_FALLBACK;
  }
}

// ============================================================
// Options / return types
// ============================================================

export interface UseChartInsightOpts {
  /** Override the factory ID getter (used in Tier2 request body). Defaults to empty string. */
  factoryId?: () => string;
  /**
   * Whether the server may use the model to select from its facts.
   * Defaults to true.
   */
  autoTier2?: boolean;
  /** Use the authenticated insight service for charts that require server analysis. */
  requireTier2?: boolean;
  /** Prefer server-rendered facts for chart shapes represented by the shared request. */
  preferFacts?: boolean;
  /** Use the progressive Blacklake endpoint with the displayed snapshot and filter range. */
  dataVersion?: () => string | undefined;
  actorKey?: () => string;
}

export interface UseChartInsightReturn {
  insight: Ref<InsightResult | null>;
  loading: Ref<boolean>;
  unavailableReason: Ref<string | null>;
}

// ============================================================
// Composable
// ============================================================

/**
 * useChartInsight — single-chart reactive insight orchestrator.
 *
 * @param source    Reactive getter returning `{ chart: ChartWithMeta } | null`.
 *                  Pass as `() => ({ chart: myChartRef.value })` or `() => null` to
 *                  skip. Watch is deep on the getter result.
 * @param perms     Reactive getter returning current UserPermissions.
 *                  If it throws or returns incomplete, defaults to finance_hidden.
 * @param opts      Optional: factoryId getter + autoTier2 flag (default true).
 *
 * @returns `{ insight, loading }` — both reactive Refs.
 */
export function useChartInsight(
  source: () => { chart: ChartWithMeta } | null,
  perms: () => UserPermissions,
  opts?: UseChartInsightOpts,
): UseChartInsightReturn {
  const autoTier2 = opts?.autoTier2 ?? true;
  const getFactoryId = () => {
    try { return opts?.factoryId?.() ?? ''; } catch { return ''; }
  };

  const insight = ref<InsightResult | null>(null);
  const loading = ref(false);
  const unavailableReason = ref<string | null>(null);

  // Stale-guard token: bumped whenever source or factoryId changes.
  // Any async path captures its token at start; on completion checks if still current.
  let _staleToken = 0;

  watch(
    // Watch source deeply so changes inside the chart object trigger re-evaluation.
    [source, getFactoryId, () => safePerms(perms).canViewFinance, () => opts?.dataVersion?.(),
      () => opts?.actorKey?.(), effectiveLocale] as const,
    async ([newSource, factoryId, , dataVersion], _previous, onCleanup) => {
      // Bump stale token — any previous in-flight request will see a mismatch.
      const token = ++_staleToken;
      const controller = new AbortController();
      onCleanup(() => {
        _staleToken++;
        controller.abort();
      });
      unavailableReason.value = null;
      insight.value = null;

      if (!newSource) {
        insight.value = null;
        loading.value = false;
        return;
      }

      if (hiddenChartMetric(newSource.chart, safePerms(perms))) {
        insight.value = null;
        loading.value = false;
        unavailableReason.value = 'PERMISSION_DENIED';
        return;
      }

      if (!factoryId || !chartFactRequest(newSource.chart, safePerms(perms), factoryId)) {
        loading.value = false;
        return;
      }

      loading.value = true;

      // Debounce: short delay to coalesce rapid watch triggers.
      await debouncePromise(DEBOUNCE_MS);

      // Stale check after debounce.
      if (_staleToken !== token) return;

      // Acquire a slot from the module-level 2-slot semaphore (may queue).
      await acquireSlot();

      // Stale check after potentially waiting in queue.
      if (_staleToken !== token) {
        releaseSlot();
        return;
      }

      try {
        // Re-read source and perms freshly — may have changed during queue wait.
        const freshSource = source();
        if (!freshSource || _staleToken !== token) {
          insight.value = null;
          loading.value = false;
          return;
        }

        const freshPerms = safePerms(perms);
        const result = dataVersion !== undefined && autoTier2
          ? await fetchChartInsightStream(freshSource.chart, freshPerms, factoryId, dataVersion, preview => {
            if (_staleToken === token) insight.value = preview;
          }, controller.signal)
          : await fetchTier2Insight(freshSource.chart, freshPerms, factoryId, controller.signal, !autoTier2);

        // Final stale check after await.
        if (_staleToken !== token) return;

        if (result === null) {
          if (opts?.requireTier2 || opts?.preferFacts) unavailableReason.value = 'RESULT_UNAVAILABLE';
          return;
        }
        if ('reason' in result) {
          if (result.reason === 'PERMISSION_DENIED') insight.value = null;
          unavailableReason.value = result.reason;
          return;
        }
        insight.value = result;
      } catch {
        if (_staleToken === token) {
          unavailableReason.value = 'SERVICE_UNAVAILABLE';
        }
      } finally {
        releaseSlot();
        if (_staleToken === token) {
          loading.value = false;
        }
      }
    },
    { immediate: true, deep: true, flush: 'sync' },
  );

  return { insight, loading, unavailableReason };
}
