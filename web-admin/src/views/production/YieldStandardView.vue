<script setup lang="ts">
import { useCompatMessages } from '@/components/compat/messages';
const { ElMessage } = useCompatMessages();
import { useT } from '@/i18n-pilot/useT';
const { t } = useT();

/**
 * 标准出成率维护 — 「一个成品投多少料出多少货」的那条基准线。
 *
 * <h3>为什么要有这个页面</h3>
 *
 * 2026-09-05 之前，`bom_recipes.overall_yield_rate` 有且只有**一个**写入者：
 * `BomYieldSuggestionServiceImpl` 在结单后把实测中位数自动写回去（appliedBy=SYSTEM，
 * 生产上改过 12 次）。人工那条路 `recalculate-apply` 端点一直在，
 * **但整个 web-admin 里 0 个调用方** —— 人类从来没有地方可以点。
 *
 * 自动回写已删除（owner 裁定「标准只能人改」），于是必须补上人能点的那一处，
 * 否则这条基准线就变成了**谁也改不了**，而下游的备料计算全靠它。
 *
 * <h3>为什么不做在工艺画布里</h3>
 *
 * 画布上那层 BOM 是**只读投影**（见 `bomOverlay.ts` 顶部注释：「不属于工艺定义」）。
 * 往只读的东西上挂写操作，会让「标准存在哪」长出第二个答案 —— 而同一个东西有两份，
 * 它一定会漂。标准挂在成品的 BomRecipe 上，就在成品这一层维护。
 *
 * <h3>这页不做什么</h3>
 *
 * ⛔ 不自动填、不批量「一键采纳建议」。系统建议只作为**参考列**显示，
 * 每一行都要人自己敲数字再保存 —— 那正是本次改动要恢复的东西。
 */
import { ref, computed, onMounted } from 'vue';

import type { CsTableColumn as TableColumn } from '@/types/csTable';
import { useAuthStore } from '@/store/modules/auth';
import { PROCESS_SECRET_LABEL, isProcessSecretRow, processSecretMessage } from '@/utils/processSecretField';
import {
  bomYieldEstimateApi,
  type RecalculatePreviewRow,
} from '@/api/bom';

const authStore = useAuthStore();

/**
 * 谁能改 —— 与后端 `PermissionServiceImpl#YIELD_STANDARD_WRITE_ROLES` 同一份口径。
 *
 * ⚠️ 前端权限 store 是**模块级**矩阵（production: 'rw'），认不出
 * `bom:yield_standard:write` 这种细粒度码，所以这里按角色判。
 * 它只是**防呆**：真正的门在后端，这里判错了顶多是按钮该灰没灰（后端照样 403）。
 * ⛔ 反过来不成立 —— 不要因为这里灰了就以为后端安全。
 */
const WRITE_ROLES = ['platform_admin', 'factory_super_admin'];

/**
 * 标准出成率的防手滑上限(%)。
 *
 * 🔴 2026-09-06 (RECON-LEGAL-VALUE-SENTINEL-20260906): 这一层原来拒绝 `>100` 且额外
 * 拒绝 `===100`（说 100 会被当成「未配置」）。两条都作废了：
 *
 * · `100` 是**合法**的零损耗值 —— 后端已删掉那个把 100.00 当哨兵的判据；
 * · `>100` 本来就合法（保水/腌制，六膳门猪舌实测 105–126%），旧上限把它们挡死了。
 *
 * ⚠️ **三层一条规则**，改这个数就要同时改另外两处，否则会有一层先说不行(形态 D)：
 *   ① 本文件这个常量（UI 输入校验）
 *   ② `BomYieldApplyRequest` 上的 `@DecimalMax("300.00")` + `BomYieldEstimateServiceImpl#assertYieldRateInRange`
 *   ③ DB 的 `bom_recipes.chk_br_yield`（`V20261101_32` 放宽到 `<= 300`）
 */
const YIELD_RATE_MAX_PERCENT = 300;
/**
 * 🔴 2026-09-05 部署后打开页面才发现: 原来写的是 `authStore.user?.role`，
 * 而 `cretas_user` 对象**根本没有 role 这个键**（实测键为
 * id/username/fullName/email/isActive/createdAt/updatedAt/userType/factoryUser）——
 * 角色在 `user.factoryUser.role`（工厂账号）或 `user.platformUser.role`（平台账号）。
 *
 * <p>后果是<b>反的</b>：`canEdit` 恒 false ⇒ 连 `factory_super_admin` 都点不了，
 * 页面顶上还挂着「你的账号只能查看」。用 `liushanmen_admin`
 * (factory_super_admin) 实测：三个「填写」按钮全部 disabled=true。</p>
 *
 * <p>⇒ 一律用 `authStore.currentRole`：它是 store 里那个<b>唯一</b>的归一化出口，
 * 处理平台/工厂两种账号形状，还把「super_admin 且无 factoryId」归一成 platform_admin。
 * ⛔ 不要再从 user 对象里自己挖 role —— 那正是这个 bug。</p>
 *
 * <p>⚠️ 这是「抄了形状没抄判据」：我照抄 CalibrationListView.vue 的
 * `authStore.user?.role === 'platform_admin'`，而<b>那一处本身就是坏的</b>（恒 false）。
 * 全仓另有 3 处同病，见 yieldStandardUsesNormalizedRole.source.spec.ts 里的登记。</p>
 */
const canEdit = computed(() => WRITE_ROLES.includes(String(authStore.currentRole ?? '')));
const factoryId = computed(() => authStore.factoryId);

const columns = computed<TableColumn<RecalculatePreviewRow>[]>(() => [
  { accessorKey: 'productName', header: t('production.production_yieldstandardview.text_55bf161cae0a') },
  { accessorKey: 'materialName', header: t('production.production_yieldstandardview.text_d3336b7505e2') },
  { id: 'current', header: t('production.production_yieldstandardview.text_ec72c7dc86e0') },
  { id: 'suggestion', header: t('production.production_yieldstandardview.text_11d4d9b4493c') },
  { id: 'actions', header: t('production.production_yieldstandardview.text_ed31fbb483ee') },
]);

const loading = ref(false);
const rows = ref<RecalculatePreviewRow[]>([]);
const saving = ref<Record<string, boolean>>({});

async function loadData() {
  if (!factoryId.value) return;
  loading.value = true;
  try {
    const res = await bomYieldEstimateApi.recalculatePreview(factoryId.value);
    rows.value = res.success && Array.isArray(res.data) ? res.data : [];
  } catch (e) {
    // ⛔ 不吞错、不把「拉不到」显示成「一条都没有」——那两件事对用户完全不同
    rows.value = [];
    ElMessage({
      message: t('production.production_yieldstandardview.text_6872dcd0f4f0', [(e as Error)?.message || e]),
      type: 'error',
      duration: 0,
      showClose: true,
    });
  } finally {
    loading.value = false;
  }
}

/** 当前值的显示 —— null 是「没填」，不是 0。 */
function currentText(row: RecalculatePreviewRow): string {
  return row.currentYieldRate == null ? t('production.production_yieldstandardview.text_64747fab2c8f') : `${row.currentYieldRate}%`;
}

/**
 * 建议值的显示。
 * ⚠️ 样本不足时后端给 null —— 显示成「样本不足」，⛔ 不要显示 0%，
 * 那会被读成「系统算出来是 0」。
 */
function suggestionText(row: RecalculatePreviewRow): string {
  if (row.suggestedYieldRate == null) {
    return row.sampleCount > 0 ? t('production.production_yieldstandardview.text_d9271b2c02f8', [row.sampleCount]) : t('production.production_yieldstandardview.text_87d76636b438');
  }
  return t('production.production_yieldstandardview.text_4ede97b3d0de', [row.suggestedYieldRate, row.sampleCount]);
}

/** 编辑弹窗(UModal)的状态: 打开时预填的是「当前值」, ⛔ 不是系统建议。 */
const editVisible = ref(false);
const edit = ref<{ row: RecalculatePreviewRow; hint: string; inputValue: string } | null>(null);
const editError = computed(() => {
  const value = edit.value?.inputValue ?? '';
  if (!edit.value || value === '') return '';
  const v = Number(value);
  if (Number.isNaN(v)) return t('production.production_yieldstandardview.text_fa388b721495');
  if (v <= 0) return t('production.production_yieldstandardview.text_60a107f21694');
  // 🔴 2026-09-06 (RECON-LEGAL-VALUE-SENTINEL-20260906): 放开 >100 与 ===100 两条拒绝。
  //    · 100% 现在是**合法**的零损耗值 —— 后端已不再把它当「未配置」哨兵。
  //    · 保水/腌制工序出成率天然 >100 (六膳门猪舌 105–126%)。
  // ⚠️ 三层同一条规则, 改这里必须同时改另外两处(形态 D):
  //    BomYieldApplyRequest 的 @DecimalMin/@DecimalMax、
  //    BomYieldEstimateServiceImpl#assertYieldRateInRange、
  //    DB 的 bom_recipes.chk_br_yield (V20261101_32 放宽到 300)。
  if (v > YIELD_RATE_MAX_PERCENT) {
    return t('production.production_yieldstandardview.text_6fd57b0091db', [YIELD_RATE_MAX_PERCENT]);
  }
  return '';
});
const editInvalid = computed(() => !edit.value?.inputValue || !!editError.value);

function handleEdit(row: RecalculatePreviewRow) {
  const hint = row.suggestedYieldRate == null
    ? t('production.production_yieldstandardview.text_96dac08256c6')
    : t('production.production_yieldstandardview.text_49ef55a896c3', [row.sampleCount, row.suggestedYieldRate]);
  edit.value = {
    row,
    hint,
    inputValue: row.currentYieldRate == null ? '' : String(row.currentYieldRate),
  };
  editVisible.value = true;
}

async function confirmEdit() {
  if (!edit.value || editInvalid.value) return;
  const { row, inputValue: input } = edit.value;
  editVisible.value = false;

  saving.value[row.recipeId] = true;
  try {
    const res = await bomYieldEstimateApi.recalculateApply(factoryId.value!, [{
      recipeId: row.recipeId,
      yieldRate: Number(input),
      // 乐观锁：拿预览时看到的值当期望值，别人改过就让后端拦下来
      expectedCurrentYieldRate: row.currentYieldRate,
    }]);
    if (res.success) {
      ElMessage.success(t('production.production_yieldstandardview.text_7cc37cc0c251', [row.productName, input]));
      await loadData();
    } else {
      ElMessage({
        message: res.message || t('production.production_yieldstandardview.text_6309a3bb5ba4'),
        type: 'error',
        duration: 0,
        showClose: true,
      });
    }
  } catch (e) {
    ElMessage({
      message: t('production.production_yieldstandardview.text_c1f9e9fc4b0a', [(e as Error)?.message || e]),
      type: 'error',
      duration: 0,
      showClose: true,
    });
  } finally {
    saving.value[row.recipeId] = false;
  }
}

onMounted(loadData);
</script>

<template>
  <div class="page-wrapper">
    <div class="cs-page-head">
      <h2>{{ t('production.yieldstandardview.text_a90f5b687dc9') }}</h2>
      <UButton icon="i-lucide-refresh-cw" color="neutral" variant="outline" :loading="loading" @click="loadData">{{ t('production.yieldstandardview.action_aee887434131') }}</UButton>
    </div>

    <UAlert color="info" variant="subtle" icon="i-lucide-info" class="intro" :title="t('production.yieldstandardview.title_c845f2f703c8')">
      <template #description>
        <div class="intro-body">
          {{ t('production.yieldstandardview.text_e0647d6e61b8') }}<b>{{ t('production.yieldstandardview.text_9d58c9db0fd6') }}</b>{{ t('production.yieldstandardview.text_ceca8607157e') }}<b>{{ t('production.yieldstandardview.text_6b8e1f3e5262') }}</b>{{ t('production.yieldstandardview.text_74db8dd1e02b') }}
        </div>
      </template>
    </UAlert>

    <UAlert
      v-if="!canEdit"
      color="warning"
      variant="subtle"
      icon="i-lucide-triangle-alert"
      class="intro"
      :title="t('production.yieldstandardview.title_a5f3f9236321')"
    >
      <template #description>
        <div class="intro-body">{{ t('production.yieldstandardview.text_bf37e5b0f3e4') }}</div>
      </template>
    </UAlert>

    <section class="cs-card">
      <UTable :data="rows" :columns="columns" :loading="loading" class="cs-table">
        <template #current-cell="{ row }">
          <span v-if="isProcessSecretRow(row.original)" :title="processSecretMessage(row.original)">
            <UBadge color="neutral" variant="outline">{{ PROCESS_SECRET_LABEL }}</UBadge>
          </span>
          <UBadge v-else-if="row.original.currentYieldRate == null" color="error" variant="outline">{{ t('production.yieldstandardview.text_64747fab2c8f') }}</UBadge>
          <span v-else class="current-value">{{ currentText(row.original) }}</span>
        </template>
        <template #suggestion-cell="{ row }">
          <span v-if="isProcessSecretRow(row.original)" class="suggestion">{{ PROCESS_SECRET_LABEL }}</span>
          <span v-else class="suggestion">{{ suggestionText(row.original) }}</span>
        </template>
        <template #actions-cell="{ row }">
          <!-- 工艺保密: 标准出成率对当前账号隐藏的行不给修改入口 (会把「已保密」当成「未填」去填) -->
          <span v-if="isProcessSecretRow(row.original)" :title="processSecretMessage(row.original)">
            <UBadge color="neutral" variant="outline">{{ t('production.yieldstandardview.text_716ee2611694') }}</UBadge>
          </span>
          <UButton
            v-else
            variant="link"
            icon="i-lucide-pencil"
            :disabled="!canEdit"
            :loading="saving[row.original.recipeId]"
            @click="handleEdit(row.original)"
          >
            {{ row.original.currentYieldRate == null ? t('production.yieldstandardview.text_369a85b919ff') : t('production.yieldstandardview.text_37090f456516') }}
          </UButton>
        </template>
        <template #empty>
          <div class="empty-hint">
            {{ t('production.yieldstandardview.text_f7999dc40755') }}<br />
            {{ t('production.yieldstandardview.text_338140f334f5') }}
          </div>
        </template>
      </UTable>
    </section>

    <UModal
      v-model:open="editVisible"
      :title="t('production.production_yieldstandardview.text_f7472b0429fc', [edit?.row.productName ?? ''])"
      :description="t('production.yieldstandardview.description_bdd8e85b5106')"
      :ui="{ content: 'max-w-[480px]', description: 'sr-only' }"
    >
      <template #body>
        <p class="edit-hint">{{ edit?.hint }}</p>
        <p class="edit-hint">{{ t('production.yieldstandardview.text_fc8c3810ffa8') }}</p>
        <UFormField :label="t('production.yieldstandardview.label_a98310fbccbe')" :error="editError || undefined">
          <UInput v-if="edit" v-model="edit.inputValue" :placeholder="t('production.yieldstandardview.placeholder_c0bd028e6f2c')" class="w-full" data-testid="yield-input" @keydown.enter="confirmEdit" />
        </UFormField>
      </template>
      <template #footer>
        <UButton color="neutral" variant="outline" @click="editVisible = false">{{ t('production.yieldstandardview.action_2cd0f3be8738') }}</UButton>
        <UButton :disabled="editInvalid" data-testid="yield-save" @click="confirmEdit">{{ t('production.yieldstandardview.action_a3030bf8f16d') }}</UButton>
      </template>
    </UModal>
  </div>
</template>

<style scoped>
.page-wrapper { padding: var(--cs-space-4); }
.intro { margin-bottom: var(--cs-space-3); }
.intro-body { line-height: 1.7; font-size: var(--cs-font); }
.current-value { font-weight: 600; font-variant-numeric: tabular-nums; }
.suggestion { color: var(--cs-muted); font-size: 13px; }
.empty-hint { padding: var(--cs-space-5); color: var(--cs-muted); line-height: 1.8; }
.edit-hint { margin: 0 0 var(--cs-space-3); color: var(--cs-muted); line-height: 1.6; }
</style>
