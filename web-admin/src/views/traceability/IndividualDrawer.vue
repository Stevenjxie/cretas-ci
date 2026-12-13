<script setup lang="ts">
import { CompatAlert, CompatButton, CompatDrawer, CompatSkeleton, CompatTag } from '@/components/compat';
import { useT } from '@/i18n-pilot/useT';
const { t } = useT();

/**
 * 个体抽屉 —— 这头牛(猪/鸭…)是谁、父母是谁、它去了哪些批次/成品/出货、同父后代与后代。
 * 「从一块好肉倒推到公牛、再看这头公牛的其它后代」是选种的最小闭环。
 *
 * 数据: `GET /{factoryId}/source-individuals/{id}/detail` (#807)。
 * 信息架构照手机端 `screens/shared/SourceIndividualDetailScreen.tsx`。
 *
 * ⛔ 三态分开: 加载中 / 出错(原话) / 有数据 —— 不留一张空档案让人以为「这头没有系谱」。
 * ⛔ 「未登记」「档案已不可查」「确实没有」三种「没有」分开说, 不显示假值。
 * 系谱 / 后代 / 同父后代里的行可点 → 抽屉内换 id (带一个返回栈, 能一层层退回来)。
 *
 * 「编辑」: `source-individuals/index.vue` 不支持 `?edit=<id>` 直接开编辑抽屉 (它没有读
 * 任何 query), 所以这里跳列表并带 `?keyword=<individualCode>` —— 列表按档案编号过滤到
 * 这一头, 用户点行上的「编辑」。列表那一侧读 `?keyword=` 是本次加的最小改动。
 */
import { computed, ref, watch } from 'vue';
import { useRouter } from 'vue-router';
import { ArrowLeft, ArrowRight, Edit } from '@element-plus/icons-vue';
import {
  getSourceIndividualDetail,
  type SourceIndividualBatchSummary,
  type SourceIndividualDetail,
  type SourceIndividualDownstream,
  type SourceIndividualPreviouslyLinkedBatch,
  type SourceIndividualSummary,
} from '@/api/sourceIndividual';
import type { LineageNode } from '@/api/traceability';
import { formatDateTime } from '@/utils/dateFormat';
import { dnaStatusLabel, dnaStatusTag, joinPresent } from './traceDisplay';
import LineageNodeRow from './LineageNodeRow.vue';

const props = defineProps<{
  individualId: string | null;
  factoryId: string;
  hideEdit?: boolean;
}>();

const visible = defineModel<boolean>({ default: false });
const router = useRouter();

const currentId = ref<string | null>(null);
/** 抽屉内换 id 时压栈, 「返回」弹栈 —— 从后代点进去还能回到父本。 */
const stack = ref<string[]>([]);
const detail = ref<SourceIndividualDetail | null>(null);
const loading = ref(false);
const error = ref<string | null>(null);
let requestSequence = 0;

watch(
  () => [visible.value, props.individualId, props.factoryId] as const,
  ([open, id]) => {
    if (!open || !id) {
      requestSequence += 1;
      return;
    }
    // 每次从外面打开都是一条新的路径: 清栈、从 props 给的 id 开始。
    stack.value = [];
    if (currentId.value === id) {
      // 同一头再点一次: id 没变, 下面那个 watcher 不会响 —— 直接重取, 让上次的错误态能被刷掉。
      void load(id);
    } else {
      currentId.value = id;
    }
  },
  { immediate: true }
);

watch(currentId, (id) => {
  if (id && visible.value) void load(id);
});

async function load(id: string) {
  const sequence = ++requestSequence;
  const factoryId = props.factoryId;
  if (!factoryId) {
    error.value = t('traceability.traceability_individualdrawer.text_c6e417ad1525');
    detail.value = null;
    loading.value = false;
    return;
  }
  loading.value = true;
  error.value = null;
  detail.value = null;
  try {
    const res = await getSourceIndividualDetail(factoryId, id);
    if (sequence !== requestSequence) return;
    if (res.success && res.data) {
      detail.value = res.data;
    } else {
      error.value = res.message || t('traceability.traceability_individualdrawer.text_95f7403cdd7b');
    }
  } catch (e) {
    if (sequence === requestSequence) error.value = String((e as Error)?.message || t('traceability.traceability_individualdrawer.text_95f7403cdd7b'));
  } finally {
    if (sequence === requestSequence) loading.value = false;
  }
}

function retry() {
  if (currentId.value) void load(currentId.value);
}

/** 抽屉内换 id (系谱 / 后代 / 同父后代 的行)。 */
function pushIndividual(id: string) {
  if (!id || id === currentId.value) return;
  if (currentId.value) stack.value.push(currentId.value);
  currentId.value = id;
}

function goBack() {
  const prev = stack.value.pop();
  if (prev) currentId.value = prev;
}

function goEdit() {
  const code = detail.value?.individual.individualCode;
  if (!code) return;
  visible.value = false;
  void router.push({ path: '/warehouse/source-individuals', query: { keyword: code } });
}

const individual = computed(() => detail.value?.individual ?? null);
/** 编码只在标题栏念一次 —— 正文首行是耳标 (现场认牛靠它), ⛔ 不把同一个编码再排一遍。 */
const title = computed(() => individual.value?.individualCode || t('traceability.traceability_individualdrawer.text_bd2ab71e8c0a'));
/** 「品种 · 来源场」—— 与来源链行上点进来的那一段是同一句, 点的是什么看到的就是什么。 */
const originLine = computed(() =>
  individual.value ? joinPresent([individual.value.breed, individual.value.originFarm]) : null
);
const identityLine = computed(() =>
  individual.value ? joinPresent([individual.value.species, individual.value.sex]) : null
);

/** 耳标末 4 位 —— 列表行上够用, 完整耳标在头部。⚠️ 耳标本身 ≤4 位就整串给。 */
function tagTail(tagNumber?: string | null): string | null {
  if (!tagNumber) return null;
  const trimmed = tagNumber.trim();
  return trimmed.length <= 4 ? trimmed : trimmed.slice(-4);
}

function summaryLine(s: SourceIndividualSummary): string | null {
  const tail = tagTail(s.tagNumber);
  return joinPresent([tail ? t('traceability.traceability_individualdrawer.text_192f752409fb', [tail]) : null, s.species, s.breed, s.sex]);
}

const hasDownstream = computed(() => {
  const d = detail.value?.downstream;
  return !!d && d.productionBatches.length + d.finishedBatches.length + d.shipments.length > 0;
});

/**
 * 原料批次也走 `LineageNodeRow` —— 与下面「生产批次 / 成品 / 出货」同一份图标与排版,
 * 左缘才对得齐 (自己画 `.row` 时少了 18px 图标 + 12px 间距, 实测差 30px)。
 * 数量拼进 name 而不是走 `showQuantity`: 那一行的标签是「投入量」, 而这里是这批的入库量。
 */
function batchNode(b: SourceIndividualBatchSummary): LineageNode {
  return {
    nodeType: 'MATERIAL_BATCH',
    nodeId: b.id,
    batchNumber: b.batchNumber,
    name: joinPresent([b.materialName, b.quantity != null ? `${b.quantity}${b.unit ?? ''}` : null]),
    resolved: true,
  };
}

function historicalBatchNode(batch: SourceIndividualPreviouslyLinkedBatch): LineageNode {
  return {
    nodeType: 'MATERIAL_BATCH',
    nodeId: batch.batchId,
    batchNumber: batch.batchNumber || t('traceability.traceability_individualdrawer.text_af01f3bcf9b8', [batch.batchId]),
  };
}

/** 「去了哪」按链的方向排: 原料批次 → 生产批次 → 成品 → 出货。只列真有内容的段。 */
function downstreamGroups(d?: SourceIndividualDownstream) {
  if (!d) return [];
  return [
    { key: 'production', label: t('traceability.individualdrawer.label_c675b0572236'), nodes: d.productionBatches },
    { key: 'finished', label: t('traceability.individualdrawer.label_68742d730ccd'), nodes: d.finishedBatches },
    { key: 'shipments', label: t('traceability.individualdrawer.label_23068a5d80ce'), nodes: d.shipments },
  ].filter((g) => g.nodes.length > 0);
}

const whereaboutGroups = computed(() => downstreamGroups(detail.value?.downstream));
const historicalGroups = computed(() => downstreamGroups(detail.value?.previouslyLinkedDownstream));
</script>

<template>
  <CompatDrawer v-model="visible" size="560px" class="individual-drawer" data-testid="individual-drawer">
    <template #header>
      <div class="drawer-header">
        <CompatButton v-if="stack.length > 0" text :icon="ArrowLeft" data-testid="drawer-back" @click="goBack">{{ t('traceability.individualdrawer.action_572cf45ba436') }}</CompatButton>
        <span class="drawer-header__title" data-testid="drawer-title">{{ title }}</span>
        <CompatButton
          v-if="individual && !hideEdit"
          size="small"
          :icon="Edit"
          data-testid="drawer-edit"
          @click="goEdit"
        >
          {{ t('traceability.individualdrawer.action_051836569928') }}
        </CompatButton>
      </div>
    </template>

    <CompatSkeleton v-if="loading" :rows="8" animated data-testid="drawer-loading" />

    <div v-else-if="error" data-testid="drawer-error">
      <CompatAlert type="error" :title="error" :closable="false" show-icon />
      <UButton color="neutral" variant="outline" class="retry" @click="retry">{{ t('traceability.individualdrawer.action_b8784c8dd563') }}</UButton>
    </div>

    <!-- 底部留白: 最后一段「后代」的 chip 不贴着抽屉底缘 (el-drawer__body 自带 20px 不够) -->
    <div v-else-if="detail && individual" class="drawer-content">
      <!-- 头部: 耳标 + DNA、品种·来源场、物种·性别、出生。编码只在标题栏 -->
      <section class="drawer-section" data-testid="drawer-identity">
        <div v-if="individual.tagNumber || dnaStatusLabel(individual.dnaVerificationStatus)" class="identity-row">
          <h3 v-if="individual.tagNumber" class="identity-tag" data-testid="drawer-tag">
            {{ t('traceability.individualdrawer.text_f94058939669') }} <span class="mono">{{ individual.tagNumber }}</span>
          </h3>
          <CompatTag
            v-if="dnaStatusLabel(individual.dnaVerificationStatus)"
            :type="dnaStatusTag(individual.dnaVerificationStatus)"
            size="small"
            round
            data-testid="drawer-dna"
          >
            {{ dnaStatusLabel(individual.dnaVerificationStatus) }}
          </CompatTag>
        </div>
        <p v-if="originLine" class="meta" data-testid="drawer-origin-line">{{ originLine }}</p>
        <p v-if="identityLine" class="meta">{{ identityLine }}</p>
        <p v-if="individual.birthDate" class="meta">{{ t('traceability.individualdrawer.text_62c46aae35c5') }}{{ individual.birthDate }}</p>
      </section>

      <!-- 系谱 -->
      <section class="drawer-section">
        <h4 class="section-title">{{ t('traceability.individualdrawer.text_7b988d4c764a') }}</h4>
        <template v-for="parent in [
          { key: 'sire', label: t('traceability.traceability_individualdrawer.text_38c8d3058150'), summary: detail.sire, registeredId: individual.sireIndividualId },
          { key: 'dam', label: t('traceability.traceability_individualdrawer.text_871c89b7b1b3'), summary: detail.dam, registeredId: individual.damIndividualId },
        ]" :key="parent.key">
          <div
            v-if="parent.summary"
            class="row is-clickable"
            role="button"
            tabindex="0"
            :data-testid="`drawer-${parent.key}`"
            @click="pushIndividual(parent.summary.id)"
            @keydown.enter.prevent="pushIndividual(parent.summary.id)"
          >
            <div class="row__body">
              <div class="row__title">{{ parent.label }} <span class="mono">{{ parent.summary.individualCode }}</span></div>
              <div v-if="summaryLine(parent.summary)" class="row__line">{{ summaryLine(parent.summary) }}</div>
            </div>
            <CompatTag
              v-if="dnaStatusLabel(parent.summary.dnaVerificationStatus)"
              :type="dnaStatusTag(parent.summary.dnaVerificationStatus)"
              size="small"
              round
            >
              {{ dnaStatusLabel(parent.summary.dnaVerificationStatus) }}
            </CompatTag>
            <span class="row__chevron"><ArrowRight /></span>
          </div>
          <div v-else class="row" :data-testid="`drawer-${parent.key}`">
            <div class="row__body">
              <div class="row__title">{{ parent.label }}</div>
              <!-- 登记过 id 而档案查不到 = 被删了; 两个都没有 = 没登记。⛔ 两句话不合并 -->
              <div v-if="parent.registeredId" class="row__line is-error">{{ t('traceability.individualdrawer.text_0bf699d4ed81') }}</div>
              <div v-else class="row__line">{{ t('traceability.individualdrawer.text_0db3db44213b') }}</div>
            </div>
          </div>
        </template>
      </section>

      <!-- 去了哪: 原料批次 → 生产批次 → 成品 → 出货 -->
      <section class="drawer-section">
        <h4 class="section-title">{{ t('traceability.individualdrawer.text_ed940fccfaeb') }}</h4>
        <el-timeline class="whereabouts">
          <el-timeline-item type="primary" placement="top" :timestamp="t('traceability.traceability_individualdrawer.text_827e3689a27f')" data-testid="drawer-batches">
            <p v-if="detail.batches.length === 0" class="muted" data-testid="drawer-batches-empty">
              {{ t('traceability.individualdrawer.text_72b9ace9d74a') }}
            </p>
            <LineageNodeRow v-for="b in detail.batches" :key="b.id" :node="batchNode(b)" :show-quantity="false">
              <!-- 条件挂在 slot 上: 没入库日期就不传 slot, 行里不留一个空 div -->
              <template v-if="b.receiptDate" #default>{{ t('traceability.individualdrawer.text_29bd64b1fc7d') }}{{ b.receiptDate }}</template>
            </LineageNodeRow>
            <p v-if="detail.batches.length > 0 && !hasDownstream" class="muted" data-testid="drawer-not-in-production">
              {{ t('traceability.individualdrawer.text_08bc75576185') }}
            </p>
          </el-timeline-item>
          <el-timeline-item
            v-for="g in whereaboutGroups"
            :key="g.key"
            type="primary"
            hollow
            placement="top"
            :timestamp="g.label"
            :data-testid="`drawer-group-${g.key}`"
          >
            <LineageNodeRow
              v-for="node in g.nodes"
              :key="`${node.nodeType}#${node.nodeId || node.batchNumber || 'unnamed'}`"
              :node="node"
              :show-quantity="false"
            />
          </el-timeline-item>
          <el-timeline-item
            v-if="detail.previouslyLinkedBatches?.length"
            type="info"
            hollow
            placement="top"
            :timestamp="t('traceability.traceability_individualdrawer.text_1219af4ac6bb')"
            data-testid="drawer-previously-linked"
          >
            <LineageNodeRow
              v-for="batch in detail.previouslyLinkedBatches"
              :key="batch.batchId"
              :node="historicalBatchNode(batch)"
              :show-quantity="false"
            >
              <div>{{ t('traceability.individualdrawer.text_8b348ad01977') }}{{ formatDateTime(batch.unlinkedAt) }}</div>
              <div>{{ t('traceability.individualdrawer.text_b9fbb8ede4cb') }}{{ batch.reason || t('traceability.individualdrawer.text_727ad2e101c8') }}</div>
              <div>{{ t('traceability.individualdrawer.text_b0a12efde7fd') }}{{ batch.operatorId != null ? t('traceability.traceability_individualdrawer.text_e3a6cf0ab4ef', [batch.operatorId]) : t('traceability.individualdrawer.text_727ad2e101c8') }}</div>
            </LineageNodeRow>
            <div v-for="group in historicalGroups" :key="group.key">
              <p class="meta">{{ t('traceability.individualdrawer.text_bdff49cd053a') }}{{ group.label }}</p>
              <LineageNodeRow
                v-for="node in group.nodes"
                :key="`${node.nodeType}#${node.nodeId}`"
                :node="node"
                :show-quantity="false"
              />
            </div>
          </el-timeline-item>
        </el-timeline>
      </section>

      <!-- 同父后代 -->
      <section class="drawer-section">
        <h4 class="section-title">{{ t('traceability.individualdrawer.text_c4fa16333bc3') }}</h4>
        <p v-if="detail.siblingsBySire.length === 0" class="muted" data-testid="drawer-siblings-empty">
          {{ individual.sireIndividualId ? t('traceability.individualdrawer.text_ff095d6b0ecc') : t('traceability.individualdrawer.text_3dfd4def70b9') }}
        </p>
        <div
          v-for="s in detail.siblingsBySire"
          :key="s.id"
          class="row is-clickable"
          role="button"
          tabindex="0"
          :data-testid="`drawer-sibling-${s.id}`"
          @click="pushIndividual(s.id)"
          @keydown.enter.prevent="pushIndividual(s.id)"
        >
          <div class="row__body">
            <div class="row__title mono">{{ s.individualCode }}</div>
            <div v-if="summaryLine(s)" class="row__line">{{ summaryLine(s) }}</div>
          </div>
          <CompatTag v-if="dnaStatusLabel(s.dnaVerificationStatus)" :type="dnaStatusTag(s.dnaVerificationStatus)" size="small" round>
            {{ dnaStatusLabel(s.dnaVerificationStatus) }}
          </CompatTag>
          <span class="row__chevron"><ArrowRight /></span>
        </div>
      </section>

      <!-- 后代 -->
      <section class="drawer-section">
        <h4 class="section-title">{{ t('traceability.individualdrawer.text_5a6b9eea1ae3') }}</h4>
        <p v-if="detail.offspring.length === 0" class="muted" data-testid="drawer-offspring-empty">{{ t('traceability.individualdrawer.text_bf14022195f1') }}</p>
        <div
          v-for="s in detail.offspring"
          :key="s.id"
          class="row is-clickable"
          role="button"
          tabindex="0"
          :data-testid="`drawer-offspring-${s.id}`"
          @click="pushIndividual(s.id)"
          @keydown.enter.prevent="pushIndividual(s.id)"
        >
          <div class="row__body">
            <div class="row__title mono">{{ s.individualCode }}</div>
            <div v-if="summaryLine(s)" class="row__line">{{ summaryLine(s) }}</div>
          </div>
          <CompatTag v-if="dnaStatusLabel(s.dnaVerificationStatus)" :type="dnaStatusTag(s.dnaVerificationStatus)" size="small" round>
            {{ dnaStatusLabel(s.dnaVerificationStatus) }}
          </CompatTag>
          <span class="row__chevron"><ArrowRight /></span>
        </div>
      </section>
    </div>
  </CompatDrawer>
</template>

<style scoped lang="scss">
.drawer-header {
  display: flex;
  align-items: center;
  gap: 8px;

  &__title {
    flex: 1;
    font-weight: 600;
    font-size: var(--font-size-md);
    color: var(--el-text-color-primary);
    font-family: var(--font-family-mono);
  }
}

// el-drawer__body 自带 20px 内边距; 再加 24px, 滚到底时「后代」最后一行 chip 与底缘之间有一整行的空。
.drawer-content {
  padding-bottom: 24px;
}

.drawer-section {
  padding-bottom: 16px;
  margin-bottom: 16px;
  border-bottom: 1px solid var(--el-border-color-light);

  &:last-child {
    border-bottom: none;
  }
}

.section-title {
  margin: 0 0 8px;
  font-size: var(--font-size-base);
  font-weight: 600;
  color: var(--el-text-color-primary);
}

.identity-row {
  display: flex;
  align-items: center;
  gap: 12px;
}

.identity-tag {
  margin: 0;
  font-size: var(--font-size-lg);
  font-weight: 600;
  color: var(--el-text-color-primary);
}

.meta {
  margin: 4px 0 0;
  color: var(--el-text-color-regular);
}

.muted {
  margin: 0;
  color: var(--el-text-color-secondary);
}

.mono {
  font-family: var(--font-family-mono);
}

.row {
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 8px 12px;
  border-radius: 8px;
  min-height: 48px;

  &.is-clickable {
    cursor: pointer;
    transition: background-color 0.2s;

    &:hover,
    &:focus-visible {
      background-color: var(--el-color-primary-light-9);
      outline: none;
    }
  }

  &__body {
    flex: 1;
    min-width: 0;
  }

  &__title {
    font-weight: 600;
    color: var(--el-text-color-primary);
  }

  &__line {
    color: var(--el-text-color-regular);

    &.is-error {
      color: var(--el-color-danger);
    }
  }

  &__chevron {
    flex: none;
    color: var(--el-text-color-secondary);
  }
}

.retry {
  margin-top: 12px;
}

.whereabouts {
  padding-left: 4px;
}
</style>
