/**
 * useCapability — Phase 3 Day 7 (Sub-Project A · 数据织网).
 *
 * Consumes GET /api/smartbi/capability/{factory_id} and exposes:
 *   - available  : Set<field> | null   (null = cache empty → fail-open permissive)
 *   - hasAll(req): boolean              (true if cache empty → fail-open)
 *   - missingOf(req): string[]
 *   - cardStatus : per-card { satisfied, missing } map (computed from CARD_MANIFEST)
 *   - suggestions: backend-supplied unlock suggestions
 *
 * Critical: we call raw fetch() instead of the shared pythonFetch() — the latter
 * runs transformKeys() which RECURSIVELY snake→camel-cases every object key.
 * That would mangle template_status entries (template codes like
 * `dish_sales_top_n` are semantic identifiers, not field names) and break
 * lookup against CARD_MANIFEST.
 *
 * Spec §5.1 (数据织网/02-A-能力驱动渲染.md v1.5 lines 758-877). Module-level
 * singleton state is intentional so all consumers share one in-flight fetch
 * (S5 inflight dedup) and one cached response.
 */
import { ref, computed, type Ref } from 'vue';
import { useAuthStore } from '@/store/modules/auth';
import {
  PYTHON_SMARTBI_URL,
  getPythonAuthHeaders,
} from '@/api/smartbi/common';
import {
  CARD_MANIFEST,
  type CardManifestEntry,
} from '@/capability/card-manifest';

export interface CapabilityResponse {
  status?: never;
  factory_id: string;
  available_fields: string[];
  template_status: Record<
    string,
    { satisfied: boolean | null; missing: string[]; deferred?: boolean }
  >;
  unlock_suggestions: Array<{
    missing_field: string;
    unlocks_count: number;
    unlocks_examples: string[];
    cta: string;
  }>;
  time_coverage: string[][] | null;
}

// Silence "unused import" if CardManifestEntry isn't referenced directly here
// — it's re-exported for callers that want the type.
export type { CardManifestEntry };

// ──────────────────────────────────────────────────────────────────────────
// Module-level singleton state (shared across all useCapability() consumers)
// ──────────────────────────────────────────────────────────────────────────
const _capabilityCache = ref<CapabilityResponse | null>(null);
const _loading = ref(false);
const _error = ref<Error | null>(null);
const _rolloutDisabledFactory = ref<string | null>(null);
let _inflight: Promise<CapabilityResponse | null> | null = null;

function responseMessage(body: unknown): string | null {
  if (!body || typeof body !== 'object') return null;
  for (const key of ['message', 'detail']) {
    const value = (body as Record<string, unknown>)[key];
    if (typeof value === 'string' && value.trim()) return value;
  }
  return null;
}

function isGradualRolloutMessage(message: string | null): boolean {
  return message !== null && /gradual\s+rollout/i.test(message);
}

/**
 * Reset state — for tests + manual logout cleanup.
 */
export function _resetCapabilityState(): void {
  _capabilityCache.value = null;
  _loading.value = false;
  _error.value = null;
  _rolloutDisabledFactory.value = null;
  _inflight = null;
}

export function useCapability() {
  const authStore = useAuthStore();

  /**
   * Fetch capability. Dedups concurrent calls via _inflight (spec S5).
   * Fail-open: errors → returns null, hasAll/missingOf return permissive
   * defaults (spec S7).
   */
  async function fetchCapability(force = false): Promise<CapabilityResponse | null> {
    const factoryId = authStore.factoryId;
    if (!factoryId) {
      // spec S8: auth-ready guard
      console.warn('[capability] auth not ready, skipping fetch');
      return null;
    }
    if (!force) {
      if (_rolloutDisabledFactory.value === factoryId) return null;
      if (_capabilityCache.value?.factory_id === factoryId) return _capabilityCache.value;
    }
    if (_inflight) return _inflight;

    _loading.value = true;
    _error.value = null;
    _rolloutDisabledFactory.value = null;

    _inflight = (async (): Promise<CapabilityResponse | null> => {
      try {
        // Raw fetch — pythonFetch's transformKeys would mangle template_status keys
        // (snake_case template codes are semantic identifiers, not field names).
        const res = await fetch(
          `${PYTHON_SMARTBI_URL}/api/smartbi/capability/${factoryId}`,
          {
            credentials: 'include',
            headers: { ...await getPythonAuthHeaders() },
          },
        );
        if (res.status === 503) {
          let body: unknown = null;
          try {
            body = await res.json();
          } catch {
            // Keep the status-only error visible when the server sends no JSON.
          }
          const message = responseMessage(body);
          if (isGradualRolloutMessage(message)) {
            _capabilityCache.value = null;
            _rolloutDisabledFactory.value = factoryId;
            console.info('[capability] 该工厂尚未开通 capability 层 (灰度中), 按宽松模式处理');
            return null;
          }
          throw new Error(
            message
              ? `capability fetch failed: 503 ${message}`
              : 'capability fetch failed: 503',
          );
        }
        if (!res.ok) throw new Error(`capability fetch failed: ${res.status}`);
        const data = (await res.json()) as CapabilityResponse | { factory_id: string; status: 'not_enabled' };
        if (data.status === 'not_enabled') {
          _capabilityCache.value = null;
          _rolloutDisabledFactory.value = factoryId;
          return null;
        }
        _capabilityCache.value = data;
        return data;
      } catch (e) {
        _error.value = e as Error;
        // spec S7 fail-open: log + null, hasAll falls back to permissive
        console.error('[capability] fetch failed, falling back to permissive mode:', e);
        return null;
      } finally {
        _loading.value = false;
        _inflight = null;
      }
    })();

    return _inflight;
  }

  /**
   * spec S6/S7 fail-open semantics:
   * - cache populated → use real data
   * - cache empty (loading or error) → return null (caller treats as
   *   "everything available")
   */
  const available = computed<Set<string> | null>(() => {
    if (!_capabilityCache.value || _capabilityCache.value.factory_id !== authStore.factoryId) return null;
    return new Set(_capabilityCache.value.available_fields);
  });

  function hasAll(requires: string[]): boolean {
    if (available.value === null) return true; // fail-open
    return requires.every((f) => available.value!.has(f));
  }

  function missingOf(requires: string[]): string[] {
    if (available.value === null) return [];
    return requires.filter((f) => !available.value!.has(f));
  }

  /**
   * spec §2.2.3: card_status computed FE-side from CARD_MANIFEST.
   */
  const cardStatus = computed<Record<string, { satisfied: boolean; missing: string[] }>>(() => {
    const status: Record<string, { satisfied: boolean; missing: string[] }> = {};
    for (const card of CARD_MANIFEST) {
      status[card.id] = {
        satisfied: hasAll(card.requires),
        missing: missingOf(card.requires),
      };
    }
    return status;
  });

  return {
    fetchCapability,
    available,
    hasAll,
    missingOf,
    cardStatus,
    loading: _loading as Ref<boolean>,
    error: _error as Ref<Error | null>,
    rolloutDisabled: computed(() => _rolloutDisabledFactory.value !== null &&
      _rolloutDisabledFactory.value === authStore.factoryId),
    suggestions: computed(() => _capabilityCache.value?.factory_id === authStore.factoryId
      ? _capabilityCache.value?.unlock_suggestions ?? []
      : []),
  };
}
