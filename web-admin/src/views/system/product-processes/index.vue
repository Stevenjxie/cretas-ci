<script setup lang="ts">
import { useT } from '@/i18n-pilot/useT';
const { t } = useT();
import { ref, computed, onMounted, onUnmounted, watch } from 'vue';
import { useRoute } from 'vue-router';
import { useAuthStore } from '@/store/modules/auth';
import { usePermissionStore } from '@/store/modules/permission';
import { ElMessage, ElMessageBox } from 'element-plus';
import { Plus, Delete, Rank, Refresh, QuestionFilled } from '@element-plus/icons-vue';
import { handleCatchError } from '@/utils/errorToast';
import {
  getActiveWorkProcesses,
  getProductWorkProcesses,
  createProductWorkProcess,
  deleteProductWorkProcess,
  batchSortProductWorkProcesses,
  updateProductWorkProcess,
  getProductWorkProcessRecommendation,
  type WorkProcessItem,
  type ProductWorkProcessItem,
  type RecommendedWorkProcess,
  type CustomFieldsTarget
} from '@/api/processProduction';
import { getOperatorUsers } from '@/api/factory';
import {
  findWorkflowsProducing,
  type WorkflowOutputDirectoryEntry
} from '@/api/productionPlan';
import ProductProcessWorkflowEditor from './workflow/ProductProcessWorkflowEditor.vue';
import WorkProcessCustomFieldsDialog from '../work-processes/WorkProcessCustomFieldsDialog.vue';
import { usePinyinFilter } from './workflow/pinyinInitials';
import { isRawMaterialOption } from './workflow/rawMaterialCatalog';
import { canWriteProductProcess } from '../products/productWriteGates';
import { PROCESS_SECRET_LABEL, isProcessSecretHidden } from '@/utils/processSecretField';

const authStore = useAuthStore();
const permissionStore = usePermissionStore();
const route = useRoute();
const factoryId = computed(() => authStore.factoryId);
/**
 * 🔴 2026-09-03: 这里原本判 `canWrite('system')` —— **与客户张权 2026-08-05
 * 「无法新建产品了」完全同形的缺陷**, 只是长在另一个页面上。
 *
 * 后端 `ProductWorkProcessController` 每个写端点要的是 `production:read_write`。
 * 实测九个角色里 **dispatcher(调度) 是 production=true / system=false** ——
 * 后端放行, 而这一页把所有写控件都藏了。
 *
 * 之所以现在才暴露: SKU 管理页那个工序抽屉走的是**正确**的闸
 * ({@link canWriteProductProcess}), 调度一直靠它配工序。抽屉在同一次改动里去掉了,
 * 若不同时把这一页的闸修对, 调度就彻底没有配工序的入口了(⇒ 去掉面板会变成一次回归)。
 */
const canWrite = computed(() => canWriteProductProcess((module) => permissionStore.canWrite(module)));
// Keep in sync with CanvasAIController.chat and the platform role bypass in RequireRoleInterceptor.
const canUseCanvasAi = computed(() => {
  const role = authStore.currentRole?.trim().toLowerCase();
  if (authStore.isPlatform) {
    return ['super_admin', 'platform_admin', 'developer', 'platform_super_admin'].some(allowed => allowed === role);
  }
  return role === 'factory_super_admin' || role === 'permission_admin';
});

interface WorkflowOwnerOption {
  id: string;
  name: string;
  code?: string | null;
  unit?: string | null;
  productCategory?: string | null;
  category?: string | null;
}

// 成品来自 product_types；原料 owner 必须来自 raw_material_types，不能再用伪产品代替。
const products = ref<WorkflowOwnerOption[]>([]);
const rawMaterials = ref<WorkflowOwnerOption[]>([]);
const selectedProductId = ref('');
const routeOwnerError = ref('');
const productsLoading = ref(false);
// 兼容链只在需要核对旧报工链路时展开，默认不占用 Workflow 画布的工作高度。
const legacyCompatibilityExpanded = ref<string[]>([]);

const FINISHED_WORKFLOW_OWNER_CATEGORIES = new Set([
  'FINISHED_PRODUCT', 'CONTRACT_MANUFACTURING', 'CUSTOMER_MATERIAL', 'DISH', 'COMBO',
]);
const finishedWorkflowOptions = computed(() =>
  products.value.filter((product) => FINISHED_WORKFLOW_OWNER_CATEGORIES.has(product.productCategory || '')));
/**
 * 原料和成品只作为既有 Workflow 的兼容检索锚点；不再是用户预先选择的编辑模式。
 * Workflow 类型由画布终端产出和根投入在发布时自动研判。
 */
const workflowOwnerOptions = computed<WorkflowOwnerOption[]>(() => [
  ...finishedWorkflowOptions.value,
  ...rawMaterials.value,
]);
const selectedOwnerIsRaw = computed(() =>
  rawMaterials.value.some((material) => material.id === selectedProductId.value));

function workflowAnchorLabel(option: WorkflowOwnerOption): string {
  if (rawMaterials.value.some((material) => material.id === option.id)) return t('production.product_processes.text_e63280c7ebcc');
  return t('production.product_processes.text_55bf161cae0a');
}

// #2: 统一选择器支持名称、编码和拼音首字母搜索。
const topProductFilter = usePinyinFilter(() => workflowOwnerOptions.value, (p) => [p.name, p.code]);
const handleTopProductFilter = topProductFilter.handleFilter;
const handleTopProductVisibleChange = topProductFilter.handleVisibleChange;
const filteredTopProducts = topProductFilter.filtered;

// 服务端已关联工序（source of truth from backend）
const linkedProcesses = ref<ProductWorkProcessItem[]>([]);
const linkedLoading = ref(false);

// 可选工序（全部活跃工序）
const allProcesses = ref<WorkProcessItem[]>([]);

// 操作员列表（小组长下拉数据源）
const operators = ref<Array<{ id: number; username: string; realName?: string; fullName?: string }>>([]);

// ─────────────────────────────────────────────
// C4 — 草稿 / 显式保存
//
// DraftItem wraps ProductWorkProcessItem with a stable string draftKey
// so we can distinguish server items (draftKey = String(id)) from
// locally-added items (draftKey = '__draft__' + workProcessId).
// ─────────────────────────────────────────────

interface DraftItem extends ProductWorkProcessItem {
  /** stable string key for v-for and draft tracking */
  draftKey: string;
  /** true = this item exists only in local draft, not yet on server */
  isPending: boolean;
}

// Local draft array — all edits operate here first
const draftLinked = ref<DraftItem[]>([]);

// dirty = draft differs from server state
const dirty = ref(false);

// saving in progress
const saving = ref(false);

// ─────────────────────────────────────────────
// 从产品复制工序链
// ─────────────────────────────────────────────
const copyChainDialogVisible = ref(false);
const copyChainSourceId = ref('');
const copyChainLoading = ref(false);

/** Products available as copy source (excludes current target) */
const copySourceProducts = computed(() =>
  products.value.filter(p => p.id !== selectedProductId.value)
);

function openCopyChainDialog() {
  copyChainSourceId.value = '';
  copyChainDialogVisible.value = true;
}

async function confirmCopyChain() {
  if (!copyChainSourceId.value || !selectedProductId.value || !factoryId.value) return;
  copyChainLoading.value = true;
  try {
    const { post } = await import('@/api/request');
    const res = await post<{ copiedCount: number }>(
      `/${factoryId.value}/product-work-processes/copy-chain?sourceProductId=${copyChainSourceId.value}&targetProductId=${selectedProductId.value}`,
      {}
    );
    if (res.success) {
      ElMessage.success(t('production.product_processes.text_27aa44b5035f', [res.data?.copiedCount ?? 0]));
      copyChainDialogVisible.value = false;
      await loadLinkedProcesses();
    } else {
      ElMessage.error(res.message || t('production.product_processes.text_753d8bb0da99'));
    }
  } catch (e) {
    handleCatchError(e, t('production.product_processes.text_19814cadb639'));
  } finally {
    copyChainLoading.value = false;
  }
}

// Pending ops to flush on save
interface PendingAdd { type: 'add'; wp: WorkProcessItem }
interface PendingRemove { type: 'remove'; serverId: number }
interface PendingSort { type: 'sort' }
/** T121: multi-assignee pending op replaces single-workerId op */
interface PendingResponsible { type: 'responsible'; serverId: number; assigneeWorkerIds: number[]; productTypeId: string; workProcessId: string }
/** Wave2: 报工粒度切换 pending op (server item only; draft-only items send reportingRequired on POST) */
interface PendingReporting { type: 'reporting'; serverId: number; reportingRequired: boolean; productTypeId: string; workProcessId: string }
/** 张权 R4: 半成品注入工序切换 pending op (server item only; draft-only items send flag on POST) */
interface PendingInjection { type: 'injection'; serverId: number; allowSemiFinishedInjection: boolean; productTypeId: string; workProcessId: string }
/** 多上游混批切换 pending op (server item only; draft-only items send flag on POST) */
interface PendingMultiSource { type: 'multiSource'; serverId: number; allowMultipleUpstreamSources: boolean; productTypeId: string; workProcessId: string }
interface PendingFinishedGoodsSource { type: 'finishedGoodsSource'; serverId: number; allowFinishedGoodsSource: boolean; productTypeId: string; workProcessId: string }
type PendingOp = PendingAdd | PendingRemove | PendingSort | PendingResponsible | PendingReporting | PendingInjection | PendingMultiSource | PendingFinishedGoodsSource;
const pendingOps = ref<PendingOp[]>([]);
const recommendationNotice = ref('');

interface AIDraftStep {
  workProcessId: string;
  processName?: string;
  processOrder?: number;
  responsibleWorkerId?: number | null;
}

/** Convert server items to DraftItems */
function toDraftItems(items: ProductWorkProcessItem[]): DraftItem[] {
  return items.map(i => ({ ...i, draftKey: String(i.id), isPending: false }));
}

/** Reset draft to server state */
function resetDraftToServer() {
  draftLinked.value = toDraftItems(linkedProcesses.value);
  dirty.value = false;
  pendingOps.value = [];
}

/** Mark dirty and push an op (dedup sort ops) */
function markDirty(op: PendingOp) {
  dirty.value = true;
  if (op.type === 'sort') {
    pendingOps.value = pendingOps.value.filter(o => o.type !== 'sort');
  }
  pendingOps.value.push(op);
}

/** Guard: ask user before switching product if there are unsaved changes */
async function guardUnsaved(): Promise<boolean> {
  if (!dirty.value) return true;
  try {
    await ElMessageBox.confirm(t('production.product_processes.text_4376a3a0479f'), t('production.product_processes.text_f56c6c82203b'), {
      confirmButtonText: t('production.product_processes.text_9d14d6e3fdb6'),
      cancelButtonText: t('production.product_processes.text_fd4b9e3b6c68'),
      type: 'warning',
    });
    return true;
  } catch {
    return false;
  }
}

/** Save all pending ops to backend */
async function handleSave() {
  if (!factoryId.value || !selectedProductId.value || !dirty.value) return;
  saving.value = true;
  try {
    const toRemove = pendingOps.value.filter((o): o is PendingRemove => o.type === 'remove');
    const toAdd = pendingOps.value.filter((o): o is PendingAdd => o.type === 'add');
    const toResponsible = pendingOps.value.filter((o): o is PendingResponsible => o.type === 'responsible');
    const toReporting = pendingOps.value.filter((o): o is PendingReporting => o.type === 'reporting');
    const toInjection = pendingOps.value.filter((o): o is PendingInjection => o.type === 'injection');
    const toMultiSource = pendingOps.value.filter((o): o is PendingMultiSource => o.type === 'multiSource');
    const toFinishedGoodsSource = pendingOps.value.filter((o): o is PendingFinishedGoodsSource => o.type === 'finishedGoodsSource');
    const needsSort = pendingOps.value.some(o =>
      o.type === 'sort' || o.type === 'add' || o.type === 'remove'
    );

    // 1. Removals (server items only)
    for (const op of toRemove) {
      await deleteProductWorkProcess(factoryId.value, op.serverId);
    }

    // 2. Additions (T121: send assigneeWorkerIds if set; else fall back to responsibleWorkerId)
    for (const op of toAdd) {
      const draftItem = draftLinked.value.find(d => d.workProcessId === op.wp.id && d.isPending);
      const assigneeWorkerIds = draftItem?.assigneeWorkerIds ?? null;
      const responsibleWorkerId = draftItem?.responsibleWorkerId ?? undefined;
      // Wave2: 草稿态工序若标了免报, 随 create 一起发 (省略 → 后端默认 true 逐道报)
      const reportingRequired = draftItem?.reportingRequired;
      // 张权 R4: 草稿态工序若标了半成品注入, 随 create 一起发 (省略 → 后端默认 false 普通工序)
      const allowSemiFinishedInjection = draftItem?.allowSemiFinishedInjection;
      // 多上游混批: 草稿态工序若开启混批, 随 create 一起发 (省略 → 后端默认 false 单批)
      const allowMultipleUpstreamSources = draftItem?.allowMultipleUpstreamSources;
      const allowFinishedGoodsSource = draftItem?.allowFinishedGoodsSource;
      await createProductWorkProcess(factoryId.value, {
        productTypeId: selectedProductId.value,
        workProcessId: op.wp.id,
        processOrder: 999, // corrected by sort step below
        ...(reportingRequired === false ? { reportingRequired: false } : {}),
        ...(allowSemiFinishedInjection === true ? { allowSemiFinishedInjection: true } : {}),
        ...(allowMultipleUpstreamSources === true ? { allowMultipleUpstreamSources: true } : {}),
        ...(allowFinishedGoodsSource === true ? { allowFinishedGoodsSource: true } : {}),
        ...(assigneeWorkerIds && assigneeWorkerIds.length > 0
          ? { assigneeWorkerIds }
          : responsibleWorkerId != null ? { responsibleWorkerId } : {}),
      });
    }

    // 3. Re-fetch to get fresh server IDs after add/remove
    const freshRes = await getProductWorkProcesses(factoryId.value, selectedProductId.value);
    let freshItems: ProductWorkProcessItem[] = [];
    if (freshRes.success && freshRes.data) {
      freshItems = Array.isArray(freshRes.data) ? freshRes.data : [];
    }

    // 4. Assignee changes (T121: use assigneeWorkerIds; fall back to legacy responsibleWorkerId clear)
    const freshByWpId = new Map(freshItems.map(i => [i.workProcessId, i]));
    for (const op of toResponsible) {
      const freshItem = freshByWpId.get(op.workProcessId);
      if (!freshItem) continue;
      // T121: always send assigneeWorkerIds (empty array = clear all assignees)
      await updateProductWorkProcess(factoryId.value, freshItem.id, {
        productTypeId: freshItem.productTypeId,
        workProcessId: freshItem.workProcessId,
        assigneeWorkerIds: op.assigneeWorkerIds,
      });
    }

    // 4b. Wave2 报工粒度变更 (server items): partial update reportingRequired
    for (const op of toReporting) {
      const freshItem = freshByWpId.get(op.workProcessId);
      if (!freshItem) continue;
      await updateProductWorkProcess(factoryId.value, freshItem.id, {
        productTypeId: freshItem.productTypeId,
        workProcessId: freshItem.workProcessId,
        reportingRequired: op.reportingRequired,
      });
    }

    // 4c. 张权 R4 半成品注入工序变更 (server items): partial update allowSemiFinishedInjection
    for (const op of toInjection) {
      const freshItem = freshByWpId.get(op.workProcessId);
      if (!freshItem) continue;
      await updateProductWorkProcess(factoryId.value, freshItem.id, {
        productTypeId: freshItem.productTypeId,
        workProcessId: freshItem.workProcessId,
        allowSemiFinishedInjection: op.allowSemiFinishedInjection,
      });
    }

    // 4d. 多上游混批变更 (server items): partial update allowMultipleUpstreamSources
    for (const op of toMultiSource) {
      const freshItem = freshByWpId.get(op.workProcessId);
      if (!freshItem) continue;
      await updateProductWorkProcess(factoryId.value, freshItem.id, {
        productTypeId: freshItem.productTypeId,
        workProcessId: freshItem.workProcessId,
        allowMultipleUpstreamSources: op.allowMultipleUpstreamSources,
      });
    }

    for (const op of toFinishedGoodsSource) {
      const freshItem = freshByWpId.get(op.workProcessId);
      if (!freshItem) continue;
      await updateProductWorkProcess(factoryId.value, freshItem.id, {
        productTypeId: freshItem.productTypeId,
        workProcessId: freshItem.workProcessId,
        allowFinishedGoodsSource: op.allowFinishedGoodsSource,
      });
    }

    // 5. Sort — align fresh items to draft order
    if (needsSort && freshItems.length > 0) {
      const draftOrder = draftLinked.value.map(d => d.workProcessId);
      const sortedFresh = [...freshItems].sort((a, b) => {
        const ai = draftOrder.indexOf(a.workProcessId);
        const bi = draftOrder.indexOf(b.workProcessId);
        return (ai === -1 ? 999 : ai) - (bi === -1 ? 999 : bi);
      });
      const sortItems = sortedFresh.map((item, i) => ({ id: item.id, processOrder: i + 1 }));
      await batchSortProductWorkProcesses(factoryId.value, sortItems);
    }

    ElMessage.success(t('production.product_processes.text_e05ddf992cc5'));
    await loadLinkedProcesses(); // reload to sync draft
  } catch (e) {
    handleCatchError(e, t('production.product_processes.text_6309a3bb5ba4'));
  } finally {
    saving.value = false;
  }
}

// ─────────────────────────────────────────────
// Data loading
// ─────────────────────────────────────────────

onMounted(async () => {
  window.addEventListener('keydown', onWorkflowViewportKeydown);
  await loadProducts();
  await loadAllProcesses();
  await loadOperators();
  if (selectedProductId.value && !selectedOwnerIsRaw.value) {
    await loadLinkedProcesses();
  }
  // 首屏也要反查 —— 直接带 query 进来的用户不会触发 watch。
  void loadProducingWorkflows(selectedProductId.value);
  await applyRouteRecommendationDraft();
});

onUnmounted(() => {
  window.removeEventListener('keydown', onWorkflowViewportKeydown);
});

function onWorkflowViewportKeydown(event: KeyboardEvent): void {
  if (event.key !== 'Escape' || event.defaultPrevented || legacyCompatibilityExpanded.value.length === 0) return;
  legacyCompatibilityExpanded.value = [];
}

// flag: suppress watch reload when guard-rejecting a product switch
let suppressNextWatch = false;

watch(selectedProductId, async (newVal, oldVal) => {
  if (newVal === oldVal) return;
  if (suppressNextWatch) { suppressNextWatch = false; return; }
  // 反查与工序加载并行, 且不能让反查失败拖垮主路径。
  void loadProducingWorkflows(newVal);
  if (newVal && !selectedOwnerIsRaw.value) {
    await loadLinkedProcesses();
  } else {
    linkedProcesses.value = [];
    resetDraftToServer();
  }
});

async function loadProducts() {
  if (!factoryId.value) return;
  productsLoading.value = true;
  try {
    const { get } = await import('@/api/request');
    // 精简「选项」端点 (id/name/... 7 字段 + @Cacheable) — 避开重 DTO 的 ~3s/422KB 全量加载。
    // 返回 {content} 信封与旧 size=1000 调用一致, 读法不变。
    const [productRes, rawRes] = await Promise.all([
      get<{ content: WorkflowOwnerOption[] }>(`/${factoryId.value}/product-types/options`),
      get<WorkflowOwnerOption[]>(`/${factoryId.value}/raw-material-types/active`),
    ]);
    if (productRes.success && productRes.data?.content && rawRes.success && Array.isArray(rawRes.data)) {
      products.value = productRes.data.content;
      rawMaterials.value = rawRes.data.filter(isRawMaterialOption);
      const selectedFromRoute = applyRouteProductSelection(route.query.productTypeId, true);
      if (!selectedFromRoute && !selectedProductId.value) {
        suppressNextWatch = true;
        // 兼容旧 ?ownerMode=RAW 深链，但它只影响初始定位，不再切换或锁定编辑模式。
        selectedProductId.value = routeQueryString(route.query.ownerMode) === 'RAW'
          ? rawMaterials.value[0]?.id || ''
          : workflowOwnerOptions.value[0]?.id || '';
      }
    }
  } catch (e) {
    handleCatchError(e, t('production.product_processes.text_aa26f5dae8a3'));
  } finally {
    productsLoading.value = false;
  }
}

function routeQueryString(value: unknown): string {
  if (Array.isArray(value)) {
    return typeof value[0] === 'string' ? value[0] : '';
  }
  return typeof value === 'string' ? value : '';
}

/**
 * URL 中的 productTypeId 是页面选择的权威来源。既处理首次加载，也处理 SPA 内从 SKU
 * 列表再次进入同一路由时组件未卸载的情况，避免沿用上一次选择。
 */
function applyRouteProductSelection(value: unknown, suppressReload = false): boolean {
  const preferredProductId = routeQueryString(value);
  if (value === undefined) {
    routeOwnerError.value = '';
    return false;
  }
  const preferredProduct = finishedWorkflowOptions.value.find((product) => product.id === preferredProductId);
  const preferredRaw = rawMaterials.value.find((material) => material.id === preferredProductId);
  const preferred = preferredProduct || preferredRaw;
  if (!preferred || (Array.isArray(value) && value.length !== 1)) {
    routeOwnerError.value = t('production.product_processes.text_31e028dd20fb');
    if (selectedProductId.value) {
      suppressNextWatch = suppressReload;
      selectedProductId.value = '';
    }
    return true; // Explicit but unavailable: never default to another object.
  }
  routeOwnerError.value = '';
  if (selectedProductId.value !== preferred.id) {
    suppressNextWatch = suppressReload;
    selectedProductId.value = preferred.id;
  }
  return true;
}

watch(() => route.query.productTypeId, (value) => {
  applyRouteProductSelection(value);
});

async function loadAllProcesses() {
  if (!factoryId.value) return;
  try {
    const res = await getActiveWorkProcesses(factoryId.value);
    if (res.success && res.data) {
      allProcesses.value = Array.isArray(res.data) ? res.data : [];
    }
  } catch {
    // silent
  }
}

async function loadOperators() {
  if (!factoryId.value) return;
  try {
    const res = await getOperatorUsers(factoryId.value);
    if (res.success && res.data) {
      operators.value = Array.isArray(res.data) ? res.data : [];
    }
  } catch (e) {
    ElMessage.warning(t('production.product_processes.text_0661af6f7528'));
  }
}

async function loadLinkedProcesses() {
  if (!factoryId.value || !selectedProductId.value) return;
  linkedLoading.value = true;
  try {
    const res = await getProductWorkProcesses(factoryId.value, selectedProductId.value);
    if (res.success && res.data) {
      linkedProcesses.value = Array.isArray(res.data) ? res.data : [];
    }
  } catch (e) {
    handleCatchError(e, t('production.product_processes.text_41271cd6f2c8'));
  } finally {
    linkedLoading.value = false;
    resetDraftToServer(); // sync draft to fresh server state
  }
}

async function applyRouteRecommendationDraft() {
  if (!factoryId.value || !selectedProductId.value) return;
  if (routeQueryString(route.query.recommend) !== '1') return;

  try {
    const res = await getProductWorkProcessRecommendation(factoryId.value, selectedProductId.value, 5);
    if (!res.success || !res.data || res.data.recommendations.length === 0) {
      ElMessage.warning(res.message || res.data?.message || t('production.product_processes.text_a965a78222df'));
      return;
    }

    let addedCount = 0;
    let skippedCount = 0;
    for (const recommendation of res.data.recommendations) {
      const alreadyInDraft = draftLinked.value.some(d => d.workProcessId === recommendation.workProcessId);
      if (alreadyInDraft) {
        continue;
      }
      const item = toWorkProcessItem(recommendation);
      if (item === null) {
        skippedCount++;
        continue;
      }
      handleAdd(item);
      addedCount++;
    }

    const skippedSuffix = skippedCount > 0 ? t('production.product_processes.text_a11343331a58', [skippedCount]) : '';
    recommendationNotice.value = t('production.product_processes.text_933cc8035526', [res.data.notice, addedCount, skippedSuffix]);
    if (addedCount > 0) {
      ElMessage.success(t('production.product_processes.text_c3b6c5124693', [addedCount]));
    } else if (skippedCount > 0) {
      ElMessage.warning(t('production.product_processes.text_370a433bf12c', [skippedCount]));
    } else {
      ElMessage.info(t('production.product_processes.text_b793793e0916'));
    }
  } catch (e) {
    handleCatchError(e, t('production.product_processes.text_166de0cc40dc'));
  }
}

function toWorkProcessItem(recommendation: RecommendedWorkProcess): WorkProcessItem | null {
  const existing = allProcesses.value.find(wp => wp.id === recommendation.workProcessId);
  if (existing) {
    return existing;
  }
  console.warn(
    `[推荐工序] workProcessId="${recommendation.workProcessId}" (${recommendation.processName}) 在工序库中不存在，已跳过，不会伪造假记录`
  );
  return null;
}

// ─────────────────────────────────────────────
// Computed
// ─────────────────────────────────────────────

// Available pool: all processes minus those in draft
const availableProcesses = computed(() => {
  const linkedIds = new Set(draftLinked.value.map(p => p.workProcessId));
  return allProcesses.value.filter(p => !linkedIds.has(p.id));
});

// Pool category filter (筛选可添加工序按类型: 前处理/加工/包装...)
const poolCategoryFilter = ref('');

// Distinct categories present in the available pool
const poolCategories = computed(() => {
  const set = new Set<string>();
  for (const p of availableProcesses.value) {
    if (p.processCategory) set.add(p.processCategory);
  }
  return Array.from(set);
});

// Available pool filtered by selected category
const filteredAvailableProcesses = computed(() => {
  if (!poolCategoryFilter.value) return availableProcesses.value;
  return availableProcesses.value.filter(p => p.processCategory === poolCategoryFilter.value);
});

const selectedProductName = computed(() => {
  return workflowOwnerOptions.value.find(p => p.id === selectedProductId.value)?.name || '';
});

// ─────────────────────────────────────────────
// 按产出反查 —— 「谁产出这个成品」
//
/** 画布抛上来的研判结论 —— 联产时顶部不再显示具体归属对象。权威在画布, 这里只消费。 */
const canvasTopologyType = ref<string>('');
// 归属对象只是**存放位置**。用户 2026-08-11 真机撞到的就是这两个数在同一屏打架:
// 画布顶部研判「原料分流」, 归属对象却写着「成品 · 拓扑成品C」。选中一个成品之后,
// 这里去问后端「有哪些已启用的图产出它」, 让用户能从产出走到图, 而不是只能从锚点走。
//
// ⛔ 用的是配置侧独立接口 findWorkflowsProducing(包含语义), 不是计划侧
// resolveWorkflowByOutputs(精确语义 + 只留最高优先层) —— 后者会把超集图丢掉,
// 而配置界面丢掉任何一张就等于用户找不到它。
// ─────────────────────────────────────────────

const producingWorkflows = ref<WorkflowOutputDirectoryEntry[]>([]);
const producingLoading = ref(false);
const producingCheckedProductId = ref('');
let producingGeneration = 0;

/** 产出它、但存放在**别的**锚点下的图 —— 这些是光看归属对象绝对找不到的。 */
const producingElsewhere = computed(() => producingWorkflows.value
  .filter(entry => entry.ownerProductTypeId !== producingCheckedProductId.value));

/** 已经查过、确认「一张都没有」—— 用来给明确空态, 而不是一张看不出所以然的空白画布。 */
const noWorkflowProducesSelection = computed(() =>
  producingCheckedProductId.value !== ''
  && !producingLoading.value
  && producingWorkflows.value.length === 0);

async function loadProducingWorkflows(productTypeId: string) {
  producingWorkflows.value = [];
  producingCheckedProductId.value = '';
  if (!factoryId.value || !productTypeId || selectedOwnerIsRaw.value) return;
  const generation = ++producingGeneration;
  producingLoading.value = true;
  try {
    const res = await findWorkflowsProducing(factoryId.value, productTypeId);
    if (generation !== producingGeneration) return;
    producingWorkflows.value = res.data?.workflows || [];
    producingCheckedProductId.value = productTypeId;
  } catch (e) {
    if (generation !== producingGeneration) return;
    // 反查失败不能伪装成「没有图产出它」—— 那是假数据。留空 checked 标记, 空态不显示。
    handleCatchError(e, t('production.product_processes.text_ca20082e6503'));
  } finally {
    if (generation === producingGeneration) producingLoading.value = false;
  }
}

/** 跳到那张图真正存放的锚点上打开它。 */
function openProducingWorkflow(entry: WorkflowOutputDirectoryEntry) {
  selectedProductId.value = entry.ownerProductTypeId;
}

function producingOutputSummary(entry: WorkflowOutputDirectoryEntry): string {
  return entry.terminalOutputs.map(output => output.productName).join('、');
}

// ─────────────────────────────────────────────
// C3 — 责任人下拉搜索 filter method
// ─────────────────────────────────────────────

// Per-item operator search query (keyed by draft item index or id)
const operatorFilterQuery = ref<Record<string, string>>({});

function filterOperator(query: string, opList: typeof operators.value) {
  if (!query) return opList;
  const q = query.toLowerCase();
  return opList.filter(op => {
    const name = (op.realName || op.fullName || op.username).toLowerCase();
    return name.includes(q);
  });
}

// Filtered operators per item (C3)
function filteredOperators(itemKey: string) {
  const q = operatorFilterQuery.value[itemKey] || '';
  return filterOperator(q, operators.value);
}

/**
 * 返回操作员的显示名称：优先 realName（即 fullName），次选 username。
 */
function operatorDisplayName(op: { id: number; username: string; realName?: string; fullName?: string }) {
  return op.realName || op.fullName || op.username;
}

/**
 * T121: 返回工序行的负责人显示名称（只读模式，支持多人）。
 */
function responsibleLabel(item: ProductWorkProcessItem): string {
  // T121: prefer assigneeWorkerIds (multi-assignee); fall back to single responsibleWorkerId
  const ids = (item.assigneeWorkerIds && item.assigneeWorkerIds.length > 0)
    ? item.assigneeWorkerIds
    : (item.responsibleWorkerId ? [item.responsibleWorkerId] : []);
  if (ids.length === 0) return '';
  return ids.map(id => {
    const op = operators.value.find(o => o.id === id);
    return op ? operatorDisplayName(op) : `#${id}`;
  }).join('、');
}

// ─────────────────────────────────────────────
// C4 — Draft CRUD handlers (no immediate API calls)
// ─────────────────────────────────────────────

/** Product selector change: guard unsaved first */
async function handleProductChange(newId: string) {
  // At this point el-select has already updated selectedProductId to newId via v-model.
  // We need the old product id before the change.
  const prevProductId = draftLinked.value.length > 0
    ? draftLinked.value[0].productTypeId
    : '';

  const ok = await guardUnsaved();
  if (!ok) {
    // User chose to continue editing — restore selectedProductId to previous product.
    // Use suppressNextWatch to prevent the watch from re-loading the old product
    // (it's already loaded; draft still has current state).
    if (prevProductId && prevProductId !== newId) {
      suppressNextWatch = true;
      selectedProductId.value = prevProductId;
    }
    return;
  }
  if (workflowOwnerOptions.value.some((option) => option.id === newId)) routeOwnerError.value = '';
  // ok — proceed; the watch will fire and load the new product
}

/** Add a process to draft (C4 draft add) */
function handleAdd(wp: WorkProcessItem) {
  if (!selectedProductId.value) return;
  const draftItem: DraftItem = {
    // id as number is required by ProductWorkProcessItem type; use 0 as sentinel for draft-only
    id: 0 as unknown as number,
    draftKey: `__draft__${wp.id}`,
    isPending: true,
    productTypeId: selectedProductId.value,
    workProcessId: wp.id,
    processOrder: draftLinked.value.length + 1,
    processName: wp.processName,
    processCategory: wp.processCategory,
    defaultUnit: wp.unit,
    unitOverride: null,
    estimatedMinutesOverride: null,
    defaultEstimatedMinutes: null,
    responsibleWorkerId: null,
    assigneeWorkerIds: null,
  };
  draftLinked.value = [...draftLinked.value, draftItem];
  markDirty({ type: 'add', wp });
}

function normalizeAIDraftStep(value: unknown): AIDraftStep | null {
  if (!isObjectRecord(value)) {
    return null;
  }

  const workProcessId = typeof value.workProcessId === 'string' ? value.workProcessId : '';
  if (!workProcessId) {
    return null;
  }

  const responsibleWorkerId = typeof value.responsibleWorkerId === 'number'
    ? value.responsibleWorkerId
    : null;
  return {
    workProcessId,
    processName: typeof value.processName === 'string' ? value.processName : undefined,
    processOrder: typeof value.processOrder === 'number' ? value.processOrder : undefined,
    responsibleWorkerId,
  };
}

function handleApplyAIDraft(payload: Record<string, unknown>): void {
  const rawDraft = payload.draft;
  if (!Array.isArray(rawDraft)) {
    ElMessage.warning(t('production.product_processes.text_b082458626fe'));
    return;
  }

  const draftSteps = rawDraft
    .map(normalizeAIDraftStep)
    .filter((row): row is AIDraftStep => row !== null)
    .sort((a, b) => (a.processOrder ?? 999) - (b.processOrder ?? 999));

  const missingNames: string[] = [];
  const processById = new Map(allProcesses.value.map(process => [process.id, process]));
  for (const step of draftSteps) {
    const wp = processById.get(step.workProcessId);
    if (!wp) {
      missingNames.push(step.processName || step.workProcessId);
      continue;
    }

    let draftItem = draftLinked.value.find(d => d.workProcessId === step.workProcessId);
    if (!draftItem) {
      handleAdd(wp);
      draftItem = draftLinked.value.find(d => d.workProcessId === step.workProcessId);
    }
    if (draftItem && step.responsibleWorkerId != null) {
      // T121: wrap single responsibleWorkerId as single-element assigneeWorkerIds list
      handleAssigneesChange(draftItem, [step.responsibleWorkerId]);
    }
  }

  if (draftSteps.length > 0) {
    const aiOrder = new Map(draftSteps.map((step, index) => [step.workProcessId, index]));
    const ordered = [...draftLinked.value]
      .sort((a, b) => {
        const ai = aiOrder.get(a.workProcessId);
        const bi = aiOrder.get(b.workProcessId);
        if (ai == null && bi == null) return a.processOrder - b.processOrder;
        if (ai == null) return 1;
        if (bi == null) return -1;
        return ai - bi;
      })
      .map((item, index) => ({ ...item, processOrder: index + 1 }));
    const orderChanged = ordered.some((item, index) => item.workProcessId !== draftLinked.value[index]?.workProcessId);
    draftLinked.value = ordered;
    if (orderChanged) {
      markDirty({ type: 'sort' });
    }
  }

  const rawMissing = payload.missingProcesses;
  if (Array.isArray(rawMissing)) {
    for (const item of rawMissing) {
      if (isObjectRecord(item)) {
        const name = item.name;
        if (typeof name === 'string') missingNames.push(name);
      }
    }
  }

  if (missingNames.length > 0) {
    ElMessage.warning(t('production.product_processes.text_ef5aeda95da1', [[...new Set(missingNames)].join('、')]));
  } else {
    ElMessage.success(t('production.product_processes.text_dd789914889a'));
  }
}

function isObjectRecord(value: unknown): value is Record<string, unknown> {
  return value !== null && typeof value === 'object';
}

/** Remove a process from draft (C4 draft remove) */
function handleRemove(item: DraftItem) {
  draftLinked.value = draftLinked.value.filter(d => d.draftKey !== item.draftKey);
  draftLinked.value = draftLinked.value.map((d, i) => ({ ...d, processOrder: i + 1 }));

  if (!item.isPending) {
    // Server item — queue delete + sort
    markDirty({ type: 'remove', serverId: item.id });
    markDirty({ type: 'sort' });
  } else {
    // Draft-only item — cancel the matching add op
    pendingOps.value = pendingOps.value.filter(
      o => !(o.type === 'add' && o.wp.id === item.workProcessId)
    );
    dirty.value = pendingOps.value.length > 0;
  }
}

/**
 * T121: Multi-assignee change handler (replaces single responsibleWorkerChange).
 * @param item - the DraftItem being edited
 * @param values - array of selected worker ids (empty array = clear all)
 */
function handleAssigneesChange(item: DraftItem, values: number[]) {
  const assigneeWorkerIds = values.length === 0 ? [] : values;
  // Keep responsibleWorkerId in sync with primary (first in list)
  const responsibleWorkerId = assigneeWorkerIds.length > 0 ? assigneeWorkerIds[0] : null;
  const idx = draftLinked.value.findIndex(d => d.draftKey === item.draftKey);
  if (idx !== -1) {
    draftLinked.value[idx] = {
      ...draftLinked.value[idx],
      assigneeWorkerIds,
      responsibleWorkerId,
    };
  }
  if (!item.isPending) {
    // Server item — dedupe and queue responsible op (T121: using assigneeWorkerIds)
    pendingOps.value = pendingOps.value.filter(
      o => !(o.type === 'responsible' && o.serverId === item.id)
    );
    markDirty({
      type: 'responsible',
      serverId: item.id,
      assigneeWorkerIds,
      productTypeId: item.productTypeId,
      workProcessId: item.workProcessId,
    });
  } else {
    // Draft-only item — tracked in local draft; sent on POST in save
    if (!dirty.value) dirty.value = true;
  }
}

/**
 * Wave2 可配置报工粒度: 切换某道工序是否需报工。
 * @param item - 被编辑的 DraftItem
 * @param value - true=逐道报(默认); false=免报(spawn 跳过)
 */
function handleReportingRequiredChange(item: DraftItem, value: boolean) {
  const idx = draftLinked.value.findIndex(d => d.draftKey === item.draftKey);
  if (idx !== -1) {
    draftLinked.value[idx] = { ...draftLinked.value[idx], reportingRequired: value };
  }
  if (!item.isPending) {
    // 服务端已存在的工序 — 去重后排队 update op
    pendingOps.value = pendingOps.value.filter(
      o => !(o.type === 'reporting' && o.serverId === item.id)
    );
    markDirty({
      type: 'reporting',
      serverId: item.id,
      reportingRequired: value,
      productTypeId: item.productTypeId,
      workProcessId: item.workProcessId,
    });
  } else {
    // 草稿态工序 — 值已记在本地草稿, POST 时随 create 一起发
    if (!dirty.value) dirty.value = true;
  }
}

/**
 * 张权 R4 半成品注入工序: 切换某道工序是否可从库里选已有半成品/成品直接投料。
 * @param item - 被编辑的 DraftItem
 * @param value - true=半成品注入工序(逐道录入显 SFI/FG picker); false=普通工序
 */
function handleInjectionChange(item: DraftItem, value: boolean) {
  const idx = draftLinked.value.findIndex(d => d.draftKey === item.draftKey);
  if (idx !== -1) {
    draftLinked.value[idx] = { ...draftLinked.value[idx], allowSemiFinishedInjection: value };
  }
  if (!item.isPending) {
    // 服务端已存在的工序 — 去重后排队 update op
    pendingOps.value = pendingOps.value.filter(
      o => !(o.type === 'injection' && o.serverId === item.id)
    );
    markDirty({
      type: 'injection',
      serverId: item.id,
      allowSemiFinishedInjection: value,
      productTypeId: item.productTypeId,
      workProcessId: item.workProcessId,
    });
  } else {
    // 草稿态工序 — 值已记在本地草稿, POST 时随 create 一起发
    if (!dirty.value) dirty.value = true;
  }
}

/**
 * 多上游混批: 切换某道工序是否可在报工时添加多个上游来源批。
 * @param item - 被编辑的 DraftItem
 * @param value - true=允许混批; false=单批
 */
function handleMultipleUpstreamSourcesChange(item: DraftItem, value: boolean) {
  const idx = draftLinked.value.findIndex(d => d.draftKey === item.draftKey);
  if (idx !== -1) {
    draftLinked.value[idx] = { ...draftLinked.value[idx], allowMultipleUpstreamSources: value };
  }
  if (!item.isPending) {
    pendingOps.value = pendingOps.value.filter(
      o => !(o.type === 'multiSource' && o.serverId === item.id)
    );
    markDirty({
      type: 'multiSource',
      serverId: item.id,
      allowMultipleUpstreamSources: value,
      productTypeId: item.productTypeId,
      workProcessId: item.workProcessId,
    });
  } else {
    if (!dirty.value) dirty.value = true;
  }
}

// ─────────────────────────────────────────────
// Move up/down (fallback buttons, C1)
// ─────────────────────────────────────────────

function handleFinishedGoodsSourceChange(item: DraftItem, value: boolean) {
  const idx = draftLinked.value.findIndex(d => d.draftKey === item.draftKey);
  if (idx !== -1) {
    draftLinked.value[idx] = { ...draftLinked.value[idx], allowFinishedGoodsSource: value };
  }
  if (!item.isPending) {
    pendingOps.value = pendingOps.value.filter(
      o => !(o.type === 'finishedGoodsSource' && o.serverId === item.id)
    );
    markDirty({
      type: 'finishedGoodsSource',
      serverId: item.id,
      allowFinishedGoodsSource: value,
      productTypeId: item.productTypeId,
      workProcessId: item.workProcessId,
    });
  } else {
    if (!dirty.value) dirty.value = true;
  }
}

function handleMoveUp(index: number) {
  if (index <= 0) return;
  const items = [...draftLinked.value];
  [items[index - 1], items[index]] = [items[index], items[index - 1]];
  draftLinked.value = items.map((d, i) => ({ ...d, processOrder: i + 1 }));
  markDirty({ type: 'sort' });
}

function handleMoveDown(index: number) {
  if (index >= draftLinked.value.length - 1) return;
  const items = [...draftLinked.value];
  [items[index], items[index + 1]] = [items[index + 1], items[index]];
  draftLinked.value = items.map((d, i) => ({ ...d, processOrder: i + 1 }));
  markDirty({ type: 'sort' });
}

// ─────────────────────────────────────────────
// C1 — Native HTML5 drag-and-drop reorder
// ─────────────────────────────────────────────

const dragFromIndex = ref<number | null>(null);
const dragOverIndex = ref<number | null>(null);

function onDragStart(index: number, event: DragEvent) {
  dragFromIndex.value = index;
  if (event.dataTransfer) {
    event.dataTransfer.effectAllowed = 'move';
    event.dataTransfer.setData('text/plain', String(index));
  }
}

function onDragOver(index: number, event: DragEvent) {
  event.preventDefault();
  if (event.dataTransfer) event.dataTransfer.dropEffect = 'move';
  dragOverIndex.value = index;
}

function onDragLeave() {
  dragOverIndex.value = null;
}

function onDrop(toIndex: number, event: DragEvent) {
  event.preventDefault();
  const fromIndex = dragFromIndex.value;
  dragFromIndex.value = null;
  dragOverIndex.value = null;
  if (fromIndex === null || fromIndex === toIndex) return;
  const items = [...draftLinked.value];
  const [moved] = items.splice(fromIndex, 1);
  items.splice(toIndex, 0, moved);
  draftLinked.value = items.map((d, i) => ({ ...d, processOrder: i + 1 }));
  markDirty({ type: 'sort' });
}

function onDragEnd() {
  dragFromIndex.value = null;
  dragOverIndex.value = null;
}

// ─────────────────────────────────────────────
// Refresh (reloads from server, discards draft if confirmed)
// ─────────────────────────────────────────────

async function handleRefresh() {
  const ok = await guardUnsaved();
  if (!ok) return;
  if (!selectedOwnerIsRaw.value) await loadLinkedProcesses();
}

// ───── 工序成本配置 (报工自动继承; 防呆: 操作员不手填会计类别/明细) ─────
const costDialogVisible = ref(false);
const costSaving = ref(false);
const costEditId = ref<number | null>(null);
const costEditName = ref('');
/** 工艺保密: 该产品的标准出成率对当前账号隐藏 */
const costYieldHidden = ref(false);
// 后端 update() @Valid 要求 productTypeId + workProcessId 非空 (即便 partial update), 否则 400。
const costEditProductTypeId = ref('');
const costEditWorkProcessId = ref('');
const costForm = ref<{
  defaultCostCategory: string; auxAllocMethod: string;
  packagingTemplate: Array<{ name: string; cost: number | null }>;
  standardYieldPct: number | null;   // 段2(B) 标准出成率, UI 用百分比 (85=85%), 保存折回小数
  auxUnitPrice: number | null;       // 段2(B) 辅料单价 元/kg
  auxBasis: string;                  // 段2(B) INPUT|OUTPUT
}>({
  defaultCostCategory: '', auxAllocMethod: '', packagingTemplate: [],
  standardYieldPct: null, auxUnitPrice: null, auxBasis: '',
});

function openCostConfig(item: any) {
  costEditId.value = item.id;
  costEditName.value = item.processName || item.workProcessId;
  costEditProductTypeId.value = item.productTypeId || selectedProductId.value || '';
  costEditWorkProcessId.value = item.workProcessId || '';
  costYieldHidden.value = isProcessSecretHidden(item, 'standardYieldRate');
  costForm.value = {
    defaultCostCategory: item.defaultCostCategory || '',
    auxAllocMethod: item.auxAllocMethod || '',
    packagingTemplate: Array.isArray(item.packagingTemplate)
      ? item.packagingTemplate.map((p: any) => ({ name: p.name, cost: Number(p.cost) }))
      : [],
    standardYieldPct: item.standardYieldRate != null ? Number(item.standardYieldRate) * 100 : null,
    auxUnitPrice: item.auxUnitPrice != null ? Number(item.auxUnitPrice) : null,
    auxBasis: item.auxBasis || '',
  };
  costDialogVisible.value = true;
}
function addPkgRow() { costForm.value.packagingTemplate.push({ name: '', cost: null }); }
function removePkgRow(i: number) { costForm.value.packagingTemplate.splice(i, 1); }

async function saveCostConfig() {
  if (costEditId.value == null) return;
  costSaving.value = true;
  try {
    const pkg = costForm.value.packagingTemplate
      .filter((r) => r.name && r.cost != null)
      .map((r) => ({ name: r.name, cost: Number(r.cost) }));
    // 仅传成本字段做 partial update (后端 null=no-change; packagingTemplate 传 [] 可清空)
    // 后端 update() @Valid 强制 productTypeId + workProcessId 非空 → 必带 (identity, update 不改值)。
    const payload: Record<string, unknown> = {
      packagingTemplate: pkg,
      productTypeId: costEditProductTypeId.value,
      workProcessId: costEditWorkProcessId.value,
    };
    if (costForm.value.defaultCostCategory) payload.defaultCostCategory = costForm.value.defaultCostCategory;
    if (costForm.value.auxAllocMethod) payload.auxAllocMethod = costForm.value.auxAllocMethod;
    // 段2(B): 标准率 UI 百分比 → 小数 (0.85); 辅料单价/基准
    if (costForm.value.standardYieldPct != null) payload.standardYieldRate = costForm.value.standardYieldPct / 100;
    if (costForm.value.auxUnitPrice != null) payload.auxUnitPrice = costForm.value.auxUnitPrice;
    if (costForm.value.auxBasis) payload.auxBasis = costForm.value.auxBasis;
    await updateProductWorkProcess(factoryId.value, costEditId.value, payload as Partial<ProductWorkProcessItem>);
    ElMessage.success(t('production.product_processes.text_4098f83e703c'));
    costDialogVisible.value = false;
    await loadLinkedProcesses();
  } catch (e) {
    handleCatchError(e, t('production.product_processes.text_bd1fc4fca29e'));
  } finally {
    costSaving.value = false;
  }
}

// ───── G2 工序自定义字段 (config-driven 逐工序电子表格自定义列, 如 波美度/添加剂量/备注 + 工艺标准) ─────
// 注意: 编辑的是 WorkProcess.customFieldSchema (共享工序目录字段, 见 WorkProcess.java), 不是
// 本页其它开关那样的 ProductWorkProcess 链接行字段 —— 因此不走 pendingOps/草稿-保存 流程,
// 弹窗保存即直接 PUT /work-processes/{id} (与 handleSave 的批量提交解耦)。
// 影响范围: 改动会作用于该 workProcessId 在**所有**产品上的自定义字段列 (工序是跨产品共享的目录项)。
// 与「工序目录」页共用同一个弹窗: 本页原先自带一份只回写 key/label/type/enabled 的编辑框,
// 加了工艺标准 (单位/标准值/上下限) 之后在这里保存会把它们静默抹掉, 所以只留一份。
const customFieldDialogVisible = ref(false);
const customFieldTarget = ref<CustomFieldsTarget | null>(null);

function openCustomFieldConfig(item: ProductWorkProcessItem) {
  customFieldTarget.value = {
    id: item.workProcessId,
    processName: item.processName,
    processCategory: item.processCategory,
    customFieldSchema: item.customFieldSchema ?? null,
  };
  customFieldDialogVisible.value = true;
}

async function onCustomFieldsSaved() {
  await loadLinkedProcesses(); // 重新拉取 join 后的 customFieldSchema
}
</script>

<template>
  <div class="page-container">
    <el-card>
      <div class="toolbar">
        <div class="toolbar-left">
          <h2 style="margin: 0">{{ t('production.product_processes.text_3a875beb0493') }}</h2>
          <el-tag type="info">{{ factoryId }}</el-tag>
          <!-- SOP 全程称这个下拉框为「归属对象」(成品归属主路线 / 原料归属分流路线), 但界面上原本
               只有 placeholder 没有标签, 照 SOP 操作的人根本找不到它 (客户 2026-07-28 反馈
               「找不到成品归属」). 补一个与 SOP 同词的可见标签, 让文档和界面对得上.

               2026-08-11: 降为**次要信息**。它只决定这张图存放在哪个对象下, 不代表这张图
               只产出它 —— 一张原料分流图的归属对象照样只能填一个成品, 于是画布顶部的
               「系统研判：原料分流」与这里的「成品 · 拓扑成品C」在同一屏上打架。
               真正说明这张图做什么的是画布顶部的「本图产出：…」。 -->
          <span class="toolbar-field-label toolbar-field-label--secondary">
            {{ t('production.product_processes.text_ad5201a21a40') }}
            <el-tooltip
              placement="bottom"
              :content="t('production.product_processes.text_5a3295e96d20')"
            >
              <el-icon class="toolbar-field-hint-icon"><QuestionFilled /></el-icon>
            </el-tooltip>
          </span>
          <!--
            联产(多原料多成品)不显示具体归属对象 (Steve 2026-08-11 拍板:
            「就是直接不给匹配对象, 就是直接显示联产就好了」)。
            N 进 M 出既没有唯一原料也没有唯一成品, 摆一个具体成品在这儿会让人以为
            这张图属于它 —— 那正是「系统研判: 联产」和这个下拉在同一屏打架的来源。
            ⚠️ 库里 product_type_id 仍然存着(它是版本谱系键, NOT NULL), 只是**不再当作
            有意义的归属展示**; 这张图靠画布顶部「本图产出」和「按产出反查」找得到。
          -->
          <div v-if="canvasTopologyType === 'JOINT_PRODUCTION'" class="joint-anchor-note"
               data-testid="joint-production-anchor">
            <el-tag type="warning" effect="plain">{{ t('production.product_processes.text_c1c2d9f5df74') }}</el-tag>
            <span>{{ t('production.product_processes.text_7cde0b691fe2') }}</span>
          </div>
          <el-select
            v-else
            v-model="selectedProductId"
            :placeholder="t('production.product_processes.text_a39a390c4b97')"
            filterable
            style="width: 360px"
            :loading="productsLoading"
            :filter-method="handleTopProductFilter"
            @visible-change="handleTopProductVisibleChange"
            @change="handleProductChange"
          >
            <el-option
              v-for="p in filteredTopProducts"
              :key="p.id"
              :label="`${workflowAnchorLabel(p)} · ${p.code ? `${p.code} — ` : ''}${p.name}`"
              :value="p.id"
            />
          </el-select>
          <span class="workflow-mode-hint">{{ t('production.product_processes.text_b6a1ff646cf1') }}</span>
        </div>
        <div class="toolbar-right">
          <el-button :icon="Refresh" @click="handleRefresh" />
        </div>
      </div>

      <!-- 按产出反查: 这个成品还被别的图产出。光看「存放位置」这些图是找不到的 —— 它们
           存放在别的锚点下(通常是那条分流路线的原料)。 -->
      <el-alert
        v-if="producingElsewhere.length"
        data-testid="produced-by-other-workflows"
        class="produced-by-alert"
        type="info"
        :closable="false"
        show-icon
      >
        <template #title>
          {{ t('production.product_processes.text_83eec76b3911') }} {{ producingElsewhere.length }} {{ t('production.product_processes.text_4ad29298162b') }}{{ selectedProductName }}」
        </template>
        <div
          v-for="entry in producingElsewhere"
          :key="entry.workflowId"
          class="produced-by-row"
        >
          <span class="produced-by-outputs">{{ t('production.product_processes.text_59e9fbe34333') }}{{ producingOutputSummary(entry) }}</span>
          <span class="produced-by-anchor">{{ t('production.product_processes.text_21a824be8e2d') }}{{ entry.ownerProductName }}{{ t('production.product_processes.text_ed10f87155e1') }}</span>
          <el-button link type="primary" @click="openProducingWorkflow(entry)">{{ t('production.product_processes.text_05c19a50b003') }}</el-button>
        </div>
      </el-alert>

      <!-- ⛔ 明确空态, 不是一张看不出所以然的空白画布。只有真的查过并且确实一张都没有时才显示
           (反查失败时 producingCheckedProductId 保持空, 这里不会误报成「没有」)。 -->
      <el-alert
        v-else-if="noWorkflowProducesSelection"
        data-testid="no-workflow-produces-selection"
        class="produced-by-alert"
        type="warning"
        :closable="false"
        show-icon
        :title="t('production.product_processes.text_0e03ec030729')"
      >
        <div class="produced-by-row">
          {{ t('production.product_processes.text_e0435a87f0de') }}
        </div>
      </el-alert>
    </el-card>

    <el-alert
      v-if="routeOwnerError"
      data-testid="workflow-owner-unavailable"
      type="error"
      :closable="false"
      show-icon
      :title="routeOwnerError"
    />

    <section class="workflow-viewport">
      <ProductProcessWorkflowEditor
        v-if="selectedProductId && !routeOwnerError"
        class="workflow-section"
        :factory-id="factoryId || ''"
        :product-type-id="selectedProductId"
        :product-name="selectedProductName"
        :can-write="canWrite"
        :can-use-canvas-ai="canUseCanvasAi"
        :raw-owner-mode="selectedOwnerIsRaw"
        @topology-change="canvasTopologyType = $event"
      />

    <el-collapse
      v-if="false"
      v-model="legacyCompatibilityExpanded"
      class="legacy-compatibility"
      data-testid="workflow-legacy-compatibility"
    >
      <el-collapse-item name="legacy">
        <template #title>
          <div class="legacy-title">
            <span>{{ t('production.product_processes.text_d522b0a6707d') }}</span>
            <el-tag size="small" type="info">{{ t('production.product_processes.text_ea75dff157ee') }}</el-tag>
          </div>
        </template>
    <div class="content-layout">
      <!-- 左：产品选择 (fixed 280px) -->
      <el-card class="product-panel">
        <template #header>
          <span style="font-weight: 600">{{ t('production.product_processes.text_8c2224e3daf9') }}</span>
        </template>
        <el-select
          v-model="selectedProductId"
          :placeholder="t('production.product_processes.text_8c2224e3daf9')"
          filterable
          style="width: 100%; margin-bottom: 12px"
          :loading="productsLoading"
          @change="handleProductChange"
        >
          <el-option v-for="p in products" :key="p.id" :label="p.name" :value="p.id" />
        </el-select>

        <div v-if="selectedProductId" class="product-info">
          <el-tag>{{ selectedProductName }}</el-tag>
          <el-text type="info" size="small" style="margin-top: 8px; display: block">
            {{ t('production.product_processes.text_008ecfa121ff') }} {{ draftLinked.length }} {{ t('production.product_processes.text_46b393e3d684') }}
          </el-text>
        </div>

      </el-card>

      <!-- 右：C2 — 左右两栏布局 (工序流程 | 可添加工序池) -->
      <el-card class="process-panel" v-loading="linkedLoading">
        <template #header>
          <div class="card-header">
            <div class="panel-titles">
              <span class="panel-title-left">{{ t('production.product_processes.text_92f01ae3499b') }}</span>
              <span class="panel-title-right" v-if="selectedProductId && canWrite">{{ t('production.product_processes.text_8c0dd6e200de') }}</span>
            </div>
          </div>
        </template>

        <div v-if="!selectedProductId" class="no-product-hint">
          <el-empty :description="t('production.product_processes.text_1ec9825f57e1')" :image-size="80" />
        </div>

        <template v-else>
          <el-alert
            v-if="recommendationNotice"
            :title="recommendationNotice"
            type="warning"
            show-icon
            :closable="false"
            style="margin-bottom: 12px"
          />
        </template>

        <div v-if="selectedProductId" class="two-column-layout">
          <!-- ───── LEFT column: 工序链 (C1 drag + C4 draft) ───── -->
          <div class="chain-column">
            <div v-if="draftLinked.length === 0" class="empty-state">
              <el-empty :description="t('production.product_processes.text_8975f01d5b10')" :image-size="60" />
            </div>

            <div
              v-for="(item, index) in draftLinked"
              :key="item.draftKey"
              class="linked-item"
              :class="{
                'is-draft': item.isPending,
                'drag-over': dragOverIndex === index,
              }"
              :draggable="canWrite"
              @dragstart="onDragStart(index, $event)"
              @dragover="onDragOver(index, $event)"
              @dragleave="onDragLeave"
              @drop="onDrop(index, $event)"
              @dragend="onDragEnd"
            >
              <!-- Drag handle hint -->
              <div class="drag-handle" v-if="canWrite" :title="t('production.product_processes.text_f1aa7326f38b')">⠿</div>

              <div class="step-number">{{ index + 1 }}</div>
              <div class="step-info">
                <div class="step-name">
                  {{ item.processName || item.workProcessId }}
                  <el-tag v-if="item.isPending" size="small" type="warning" style="margin-left: 6px">{{ t('production.product_processes.text_75b554d94fb4') }}</el-tag>
                </div>
                <div class="step-meta">
                  <el-tag v-if="item.processCategory" size="small" type="info">{{ item.processCategory }}</el-tag>
                  <span class="step-unit">{{ t('production.product_processes.text_43791c715566') }} {{ item.unitOverride || item.defaultUnit || '-' }}</span>
                  <!-- Wave2 可配置报工粒度: 是否需报工 (默认勾选=逐道报; 取消=该工序免报) -->
                  <span class="step-reporting" v-if="canWrite">
                    <el-switch
                      :model-value="item.reportingRequired !== false"
                      size="small"
                      inline-prompt
                      :active-text="t('production.product_processes.text_ffadae4a5588')"
                      :inactive-text="t('production.product_processes.text_357b363a8d2e')"
                      @change="(val: boolean) => handleReportingRequiredChange(item, val)"
                    />
                    <el-tooltip
                      :content="t('production.product_processes.text_770aba23d4d6')"
                      placement="top"
                    >
                      <el-icon class="reporting-hint"><QuestionFilled /></el-icon>
                    </el-tooltip>
                  </span>
                  <el-tag v-else-if="item.reportingRequired === false" size="small" type="warning">{{ t('production.product_processes.text_357b363a8d2e') }}</el-tag>
                  <!-- 张权 R4 半成品注入工序: 开启后该工序逐道录入可从库里选已有半成品/成品直接投料 -->
                  <span class="step-injection" v-if="canWrite">
                    <el-switch
                      :model-value="item.allowSemiFinishedInjection === true"
                      size="small"
                      inline-prompt
                      :active-text="t('production.product_processes.text_af4c8afcf762')"
                      :inactive-text="t('production.product_processes.text_3debd53fecd7')"
                      @change="(val: boolean) => handleInjectionChange(item, val)"
                    />
                    <el-tooltip placement="top">
                      <template #content>
                        {{ t('production.product_processes.text_fd59501c3ba6') }}<br />
                        {{ t('production.product_processes.text_504adebee52f') }}<br />
                        {{ t('production.product_processes.text_aa9713b6dc9b') }}
                      </template>
                      <el-icon class="reporting-hint"><QuestionFilled /></el-icon>
                    </el-tooltip>
                  </span>
                  <el-tag v-else-if="item.allowSemiFinishedInjection === true" size="small" type="success">{{ t('production.product_processes.text_af4c8afcf762') }}</el-tag>
                  <!-- 多上游混批: 开启后本道报工可添加多个上游来源批, 关闭后只允许单一上游批次 -->
                  <span class="step-injection" v-if="canWrite">
                    <el-switch
                      :model-value="item.allowMultipleUpstreamSources === true"
                      size="small"
                      inline-prompt
                      :active-text="t('production.product_processes.text_fd370509ba3c')"
                      :inactive-text="t('production.product_processes.text_d1085fb77bc4')"
                      @change="(val: boolean) => handleMultipleUpstreamSourcesChange(item, val)"
                    />
                    <el-tooltip placement="top">
                      <template #content>
                        {{ t('production.product_processes.text_0fca2db70c5e') }}<br />
                        {{ t('production.product_processes.text_71ce28435159') }}
                      </template>
                      <el-icon class="reporting-hint"><QuestionFilled /></el-icon>
                    </el-tooltip>
                  </span>
                  <!-- 5988 成品源: 开启后报工来源可额外选择同产品族成品库存 -->
                  <span class="step-injection" v-if="canWrite">
                    <el-switch
                      :model-value="item.allowFinishedGoodsSource === true"
                      size="small"
                      inline-prompt
                      :active-text="t('production.product_processes.text_c2370827c4d1')"
                      :inactive-text="t('production.product_processes.text_92be9e0f7c65')"
                      @change="(val: boolean) => handleFinishedGoodsSourceChange(item, val)"
                    />
                    <el-tooltip
                      :content="t('production.product_processes.text_422e6804bafd')"
                      placement="top"
                    >
                      <el-icon class="reporting-hint"><QuestionFilled /></el-icon>
                    </el-tooltip>
                  </span>
                  <template v-else>
                    <el-tag v-if="item.allowMultipleUpstreamSources === true" size="small" type="success">{{ t('production.product_processes.text_fd370509ba3c') }}</el-tag>
                    <el-tag v-if="item.allowFinishedGoodsSource === true" size="small" type="warning">{{ t('production.product_processes.text_c2370827c4d1') }}</el-tag>
                  </template>
                  <!-- G2 自定义字段: 已配置且至少 1 个启用项时显示提示 (Rule 1: 预先显示边界); 与读写模式无关, 始终展示汇总 -->
                  <el-tag
                    v-if="Array.isArray(item.customFieldSchema) && item.customFieldSchema.some((f: any) => f.enabled !== false)"
                    size="small" type="success">
                    {{ t('production.product_processes.text_77fa575e2174') }}{{ item.customFieldSchema.filter((f: any) => f.enabled !== false).length }}
                  </el-tag>
                </div>

                <!-- C3 / T121 — 多人负责多选下拉 (filterable, multiple) -->
                <div class="step-leader" v-if="canWrite">
                  <el-select
                    :model-value="item.assigneeWorkerIds ?? (item.responsibleWorkerId ? [item.responsibleWorkerId] : [])"
                    multiple
                    collapse-tags
                    collapse-tags-tooltip
                    :placeholder="t('production.product_processes.text_6368d7bc05b9')"
                    clearable
                    filterable
                    :filter-method="(q: string) => { operatorFilterQuery[item.draftKey] = q }"
                    size="small"
                    style="width: 200px"
                    @change="(vals: number[]) => handleAssigneesChange(item, vals)"
                  >
                    <el-option
                      v-for="op in filteredOperators(item.draftKey)"
                      :key="op.id"
                      :label="operatorDisplayName(op)"
                      :value="op.id"
                    />
                  </el-select>
                </div>
                <div class="step-leader-readonly" v-else-if="item.responsibleWorkerId || (item.assigneeWorkerIds && item.assigneeWorkerIds.length > 0)">
                  <el-text type="info" size="small">
                    {{ t('production.product_processes.text_a1bee1c3eaad') }} {{ responsibleLabel(item) }}
                  </el-text>
                </div>
              </div>

              <div class="step-actions" v-if="canWrite">
                <el-button text size="small" v-if="!item.isPending" @click="openCostConfig(item)" :title="t('production.product_processes.text_7dc2c480abc4')">{{ t('production.product_processes.text_639de58eb608') }}</el-button>
                <el-button text size="small" v-if="!item.isPending" @click="openCustomFieldConfig(item)" :title="t('production.product_processes.text_3e41cabc0d7a')">{{ t('production.product_processes.text_49ecd0e342d6') }}</el-button>
                <el-button text size="small" :disabled="index === 0" @click="handleMoveUp(index)" :title="t('production.product_processes.text_f853a70b1204')">
                  <el-icon><Rank /></el-icon>
                </el-button>
                <el-button text size="small" :disabled="index === draftLinked.length - 1" @click="handleMoveDown(index)" :title="t('production.product_processes.text_e75e8b4e5c97')">
                  <el-icon><Rank /></el-icon>
                </el-button>
                <el-button type="danger" text size="small" @click="handleRemove(item)" :title="t('production.product_processes.text_6135d4159e89')">
                  <el-icon><Delete /></el-icon>
                </el-button>
              </div>
            </div>
          </div>

          <!-- ───── C2 Separator ───── -->
          <div class="column-divider" v-if="canWrite"></div>

          <!-- ───── RIGHT column: 可添加工序池 ───── -->
          <div class="pool-column" v-if="canWrite">
            <div class="pool-filter">
              <el-select
                v-model="poolCategoryFilter"
                :placeholder="t('production.product_processes.text_267c4a7a86dd')"
                clearable
                size="small"
                style="width: 100%"
              >
                <el-option :label="t('production.product_processes.text_267c4a7a86dd')" value="" />
                <el-option v-for="cat in poolCategories" :key="cat" :label="cat" :value="cat" />
              </el-select>
            </div>
            <div v-if="filteredAvailableProcesses.length === 0" class="empty-hint">
              <el-text type="info" size="small">
                {{ availableProcesses.length === 0 ? t('production.product_processes.text_76de08266dc9') : t('production.product_processes.text_53ab7f3ddfc5') }}
              </el-text>
            </div>
            <div v-for="wp in filteredAvailableProcesses" :key="wp.id" class="available-item">
              <div class="available-info">
                <span class="available-name">{{ wp.processName }}</span>
                <el-tag v-if="wp.processCategory" size="small" type="info">{{ wp.processCategory }}</el-tag>
                <span class="available-unit">{{ wp.unit }}</span>
              </div>
              <el-button type="primary" text size="small" :icon="Plus" @click="handleAdd(wp)">{{ t('production.product_processes.text_7a8a11ead507') }}</el-button>
            </div>
          </div>
        </div>
      </el-card>
    </div>
      </el-collapse-item>
    </el-collapse>
    </section>

    <!-- 工序成本配置 dialog (报工自动继承) -->
    <el-dialog v-model="costDialogVisible" :title="t('production.product_processes.text_d055c9882470', [costEditName])" width="540px">
      <el-alert type="info" :closable="false" show-icon style="margin-bottom: 12px"
        :title="t('production.product_processes.text_7011bceb6123')" />
      <el-form label-width="120px">
        <el-form-item :label="t('production.product_processes.text_b4325094197f')">
          <el-select v-model="costForm.defaultCostCategory" clearable :placeholder="t('production.product_processes.text_f36f3d52e1df')" style="width: 100%">
            <el-option :label="t('production.product_processes.text_b0763eae66e2')" value="RAW_MATERIAL" />
            <el-option :label="t('production.product_processes.text_128a4d9d5753')" value="SEASONING" />
            <el-option :label="t('production.product_processes.text_e0c5a8062d15')" value="AUXILIARY" />
            <el-option :label="t('production.product_processes.text_914402eaeacb')" value="PACKAGING" />
            <el-option :label="t('production.product_processes.text_caabd2e0031b')" value="OTHER" />
          </el-select>
        </el-form-item>
        <el-form-item :label="t('production.product_processes.text_de9d8fb3f046')">
          <el-select v-model="costForm.auxAllocMethod" clearable :placeholder="t('production.product_processes.text_4e30d7c9ed2b')" style="width: 100%">
            <el-option :label="t('production.product_processes.text_7c0d0cbc2184')" value="BY_OUTPUT" />
            <el-option :label="t('production.product_processes.text_e09920c8ad50')" value="FIXED_RATIO" />
          </el-select>
        </el-form-item>
        <el-divider content-position="left" style="margin: 4px 0 12px">{{ t('production.product_processes.text_44228cb1384d') }}</el-divider>
        <el-form-item :label="t('production.product_processes.text_ec72c7dc86e0')">
          <!-- 工艺保密: 无授权时后端不下发标准出成率; 不给输入框, 免得把空当成「没填」再去填 -->
          <el-tag v-if="costYieldHidden" type="info" effect="plain">{{ PROCESS_SECRET_LABEL }}{{ t('production.product_processes.text_edc88e391078') }}</el-tag>
          <el-input-number v-else v-model="costForm.standardYieldPct" :min="0" :max="300" :precision="2"
            controls-position="right" :placeholder="t('production.product_processes.text_0c6661763a3f')" style="width: 200px" />
          <span style="margin-left: 8px; color: #909399; font-size: 12px">{{ t('production.product_processes.text_e54ee98f8750') }}</span>
        </el-form-item>
        <el-form-item :label="t('production.product_processes.text_2d53478a4ef2')">
          <el-input-number v-model="costForm.auxUnitPrice" :min="0" :precision="4"
            controls-position="right" :placeholder="t('production.product_processes.text_9323c9559882')" style="width: 200px" />
          <span style="margin-left: 8px; color: #909399; font-size: 12px">{{ t('production.product_processes.text_d650075ea9f2') }}</span>
        </el-form-item>
        <el-form-item :label="t('production.product_processes.text_015858f39cf6')">
          <el-select v-model="costForm.auxBasis" clearable :placeholder="t('production.product_processes.text_98d29b39de8f')" style="width: 200px">
            <el-option :label="t('production.product_processes.text_82cb1c14f05a')" value="INPUT" />
            <el-option :label="t('production.product_processes.text_9868b2b2cfe0')" value="OUTPUT" />
          </el-select>
          <span style="margin-left: 8px; color: #909399; font-size: 12px">{{ t('production.product_processes.text_70359d7d7fd6') }}</span>
        </el-form-item>
        <el-form-item :label="t('production.product_processes.text_e2c45eed3714')">
          <div style="width: 100%">
            <div v-for="(row, i) in costForm.packagingTemplate" :key="i" style="display:flex; gap:8px; margin-bottom:6px">
              <el-input v-model="row.name" :placeholder="t('production.product_processes.text_fa9d9841f621')" style="flex:1" />
              <el-input-number v-model="row.cost" :min="0" :precision="2" controls-position="right" style="width:140px" />
              <el-button text type="danger" @click="removePkgRow(i)">{{ t('production.product_processes.text_8d3ba65b9421') }}</el-button>
            </div>
            <el-button text type="primary" @click="addPkgRow">{{ t('production.product_processes.text_c841bacba358') }}</el-button>
          </div>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="costDialogVisible = false">{{ t('production.product_processes.text_2cd0f3be8738') }}</el-button>
        <el-button type="primary" :loading="costSaving" @click="saveCostConfig">{{ t('production.product_processes.text_a3030bf8f16d') }}</el-button>
      </template>
    </el-dialog>

    <!-- G2 工序自定义字段 dialog (与工序目录页同一个组件) -->
    <WorkProcessCustomFieldsDialog
      v-model="customFieldDialogVisible"
      :factory-id="factoryId"
      :work-process="customFieldTarget"
      :can-write="canWrite"
      @saved="onCustomFieldsSaved"
    />

    <!-- 从产品复制工序链 dialog -->
    <el-dialog
      v-model="copyChainDialogVisible"
      :title="t('production.product_processes.text_8c0028129555')"
      width="420px"
      :close-on-click-modal="false"
    >
      <el-form label-width="90px">
        <el-form-item :label="t('production.product_processes.text_6bf1b15bb068')">
          <el-tag>{{ selectedProductName }}</el-tag>
        </el-form-item>
        <el-form-item :label="t('production.product_processes.text_bc5fb37a26de')">
          <el-select
            v-model="copyChainSourceId"
            :placeholder="t('production.product_processes.text_4f4ef63498b2')"
            filterable
            style="width: 100%"
          >
            <el-option
              v-for="p in copySourceProducts"
              :key="p.id"
              :label="p.name"
              :value="p.id"
            />
          </el-select>
        </el-form-item>
      </el-form>
      <el-alert
        type="warning"
        :closable="false"
        show-icon
        style="margin-top: 4px"
        :title="t('production.product_processes.text_fb0c1698196b')"
      />
      <template #footer>
        <el-button @click="copyChainDialogVisible = false">{{ t('production.product_processes.text_2cd0f3be8738') }}</el-button>
        <el-button
          type="primary"
          :disabled="!copyChainSourceId"
          :loading="copyChainLoading"
          @click="confirmCopyChain"
        >{{ t('production.product_processes.text_559e976912d7') }}</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>

.joint-anchor-note {
  display: flex;
  align-items: center;
  gap: 8px;
  width: 360px;
  color: var(--el-text-color-secondary);
  font-size: 13px;
  line-height: 1.5;
}
.page-container { padding: 20px; }
.toolbar { display: flex; justify-content: space-between; align-items: center; }
.toolbar-left { display: flex; align-items: center; gap: 12px; }
.toolbar-field-label { color: #606266; font-size: 14px; white-space: nowrap; }
/* 归属对象已降为次要信息 —— 真正说明这张图做什么的是画布顶部的「本图产出」。 */
.toolbar-field-label--secondary { color: #909399; font-size: 13px; display: inline-flex; align-items: center; gap: 4px; }
.toolbar-field-hint-icon { color: #909399; font-size: 14px; }
.produced-by-alert { margin-top: 10px; }
.produced-by-row { display: flex; align-items: center; gap: 12px; flex-wrap: wrap; line-height: 1.9; }
.produced-by-outputs { font-weight: 600; }
.produced-by-anchor { color: #909399; }
.toolbar-right { display: flex; align-items: center; gap: 8px; }
.workflow-mode-hint { margin: 0 6px 0 4px; color: #909399; cursor: pointer; vertical-align: middle; }
.workflow-mode-hint:hover, .workflow-mode-hint:focus { color: var(--el-color-primary); outline: none; }
.workflow-viewport { position: relative; isolation: isolate; margin-top: 12px; }
.workflow-section { margin: 0; }
.legacy-compatibility {
  position: absolute; left: 12px; bottom: 12px; z-index: 48;
  width: min(620px, calc(100% - 430px)); max-height: min(56%, 420px);
  overflow: auto; border: 1px solid #edf2f7; border-radius: 10px; background: #fff;
  box-shadow: 0 6px 24px rgb(27 101 168 / 14%);
}
.legacy-compatibility :deep(.el-collapse-item__header) { padding: 0 16px; border-radius: 10px; }
.legacy-compatibility :deep(.el-collapse-item__content) { padding: 0 16px 16px; max-height: 360px; overflow: auto; }
.legacy-title { display: flex; align-items: center; gap: 8px; color: #475467; font-weight: 600; }
@media (max-width: 900px) {
  .legacy-compatibility { position: relative; left: auto; bottom: auto; width: auto; max-height: none; margin-top: 12px; }
}

/* C4 status indicators */
.dirty-indicator { font-size: 13px; color: #e6a23c; font-weight: 500; }
.clean-indicator { font-size: 13px; color: #67c23a; font-weight: 500; }

.content-layout {
  display: flex;
  gap: 16px;
  margin-top: 16px;
}
.product-panel { width: 340px; flex-shrink: 0; }
.process-panel { flex: 1; min-width: 0; }

.card-header { display: flex; justify-content: space-between; align-items: center; }
.product-info { padding: 8px 0; }

/* C2 — two-column layout inside the right card */
.panel-titles {
  display: flex;
  gap: 0;
  width: 100%;
}
.panel-title-left {
  flex: 1;
  font-weight: 600;
  font-size: 14px;
}
.panel-title-right {
  width: 320px;
  flex-shrink: 0;
  font-weight: 600;
  font-size: 14px;
  color: #606266;
  padding-left: 16px;
  border-left: 1px solid #e4e7ed;
  box-sizing: border-box;
}

.no-product-hint { padding: 20px 0; }

.two-column-layout {
  display: flex;
  gap: 0;
  min-height: 300px;
}

/* Left chain column */
.chain-column {
  flex: 1;
  min-width: 0;
  padding-right: 16px;
  overflow-y: auto;
  max-height: 70vh;
}

/* Separator */
.column-divider {
  width: 1px;
  background: #e4e7ed;
  flex-shrink: 0;
  margin: 0 4px;
}

/* Right pool column */
.pool-column {
  width: 320px;
  flex-shrink: 0;
  padding-left: 16px;
  overflow-y: auto;
  max-height: 70vh;
}

/* Pool category filter (sticky on top while scrolling) */
.pool-filter {
  position: sticky;
  top: 0;
  z-index: 1;
  background: #fff;
  padding-bottom: 8px;
  margin-bottom: 4px;
}

/* Linked item row (C1 drag-enabled) */
.linked-item {
  display: flex;
  align-items: center;
  padding: 10px 8px;
  margin-bottom: 8px;
  border: 1px solid #e4e7ed;
  border-radius: 8px;
  background: #fafafa;
  transition: background 0.15s, border-color 0.15s;
  cursor: grab;
  user-select: none;
}
.linked-item:active { cursor: grabbing; }
.linked-item:hover { background: #f0f9ff; border-color: var(--el-color-primary); }
.linked-item.is-draft { border-style: dashed; border-color: #e6a23c; background: #fffbe6; }
.linked-item.drag-over { border-color: var(--el-color-primary); background: #ecf5ff; border-style: solid; }

/* Drag handle */
.drag-handle {
  font-size: 18px;
  color: #c0c4cc;
  cursor: grab;
  padding: 0 4px 0 0;
  flex-shrink: 0;
  line-height: 1;
}
.drag-handle:hover { color: #909399; }

.step-number {
  width: 28px;
  height: 28px;
  border-radius: 50%;
  background: var(--el-color-primary);
  color: #fff;
  display: flex;
  align-items: center;
  justify-content: center;
  font-weight: 700;
  font-size: 13px;
  flex-shrink: 0;
  margin-right: 10px;
}
.step-info { flex: 1; min-width: 0; }
.step-name { font-weight: 600; font-size: 14px; color: #333; display: flex; align-items: center; flex-wrap: wrap; gap: 4px; }
.step-meta { display: flex; align-items: center; gap: 8px; margin-top: 4px; flex-wrap: wrap; }
.step-unit { font-size: 12px; color: #909399; }
.step-actions { display: flex; gap: 2px; flex-shrink: 0; margin-left: 4px; }

.step-leader { margin-top: 6px; }
.step-leader-readonly { margin-top: 4px; }

/* Pool (right column) */
.available-item {
  display: flex;
  justify-content: space-between;
  align-items: center;
  padding: 8px 4px;
  border-bottom: 1px solid #f0f0f0;
}
.available-item:last-child { border-bottom: none; }
.available-info { display: flex; align-items: center; gap: 6px; flex: 1; min-width: 0; }
.available-name { font-size: 13px; color: #333; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
.available-unit { font-size: 12px; color: #909399; flex-shrink: 0; }

.empty-state { padding: 20px 0; }
.empty-hint { padding: 12px; text-align: center; }
</style>
