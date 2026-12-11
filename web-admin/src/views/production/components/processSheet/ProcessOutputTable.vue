<script setup lang="ts">
import { CompatCheckbox, CompatInputNumber, CompatTag } from '@/components/compat';

import { useT } from '@/i18n-pilot/useT';
/**
 * 产出明细 —— 紧凑表格布局。
 *
 * 客户实测反馈: 每条产出各占一整块(头部 + 4 列字段 + 副产区 + 重量提示), 同一个产出品名在一张卡里
 * 出现三次(作业时间、产出明细、扣料结果), 「视觉上很散」。这里把作业时间并进产出行, 副产与成本分摊
 * 收进按需展开区, 一条产出一行。
 *
 * 无障碍: 表头只是视觉对齐用 (aria-hidden), 每个控件自带 aria-label —— 否则表格化之后
 * 屏幕阅读器会念到一串没有名字的输入框。
 *
 * 副产区用 v-show 而不是 v-if: 它是「按需填写」不是「按需存在」, 折叠状态下依然要能被
 * 表单校验和既有测试找到 (per ProcessDataTable.portReporting.spec.ts)。
 */
import { ref } from 'vue';
import { ArrowDown, ArrowRight, Warning } from '@element-plus/icons-vue';
import { boundOutputRoleLabel, outputGridTemplate, type MultiOutputLine, type OutputLineView } from './processSheetOutputs';

const { t } = useT();

const props = defineProps<{
  views: OutputLineView[];
  /** 产出维度无法统一时才要人工填分摊比例。 */
  showCostAllocation: boolean;
  /** 标题右侧的说明文字; 卡片/表格两种视图措辞不同。 */
  hint: string;
  /**
   * 画布上只配了副产、没有主产出时的说明。
   *
   * ⛔ 这一态不能静默: 没有主产出行就没地方挂副产区, 副产被提升成独立行 ——
   * 用户必须知道这是配置缺口而不是本来就长这样。
   */
  orphanByproductNotice?: string | null;
}>();

const emit = defineEmits<{
  (e: 'toggle-select', portId: string, selected: boolean): void;
  (e: 'open-spec', line: MultiOutputLine): void;
  /** 回料数量变化 —— 父组件据此把「填了数量」的回料自动选用 (选用联动规则只在父组件)。 */
  (e: 'output-quantity-change', portId: string, quantity: number | null): void;
}>();

/** 展开了副产/成本分摊的端口 id。默认全收起 —— 绝大多数报工不填这两项。 */
const expanded = ref<Set<string>>(new Set());

function detailOpen(portId: string): boolean {
  return expanded.value.has(portId);
}

function toggleDetail(portId: string): void {
  const next = new Set(expanded.value);
  if (next.has(portId)) next.delete(portId); else next.add(portId);
  expanded.value = next;
}

function withSelector(): boolean {
  return props.views.some((view) => view.selectorVisible);
}

function gridStyle(): Record<string, string> {
  return { gridTemplateColumns: outputGridTemplate(withSelector()) };
}
</script>

<template>
  <div class="sp-io">
    <div class="sp-io-title">
      <span><b>③</b> {{ t('production.process_output_table.output_count_2465f0e7facb', { count: views.length }) }}</span>
      <span>{{ hint }}</span>
    </div>

    <div v-if="orphanByproductNotice" class="sp-io-orphan" data-testid="byproduct-orphan-notice">
      <span><Warning /></span>
      <span>{{ orphanByproductNotice }}</span>
    </div>

    <div class="sp-io-table">
      <div class="sp-io-head" :style="gridStyle()" aria-hidden="true">
        <span v-if="withSelector()">{{ t('production.process_output_table.text_ecf48370147e') }}</span>
        <span>{{ t('production.processoutput.output_product_821dabd951e0') }}</span>
        <span><i class="sp-required">*</i>{{ t('production.process_output_table.text_655d269295bb') }}</span>
        <span>{{ t('production.process_output_table.text_14026dc5dd7f') }}</span>
        <span>{{ t('production.process_output_table.text_6a9906c79f26') }}</span>
        <span>{{ t('production.process_output_table.text_f50276449943') }}</span>
        <span>{{ t('production.process_output_table.text_389485a87c70') }}</span>
        <span>{{ t('production.process_output_table.text_01a6dad57598') }}</span>
        <span></span>
      </div>

      <div
        v-for="(view, vi) in views"
        :key="view.line.workflowPortId || vi"
        data-testid="workflow-output-line"
        class="sp-io-line"
        :class="{ 'sp-port-unselected': !view.line.selected }"
      >
        <div class="sp-io-row" :style="gridStyle()">
          <span v-if="withSelector()" class="sp-io-cell">
            <CompatCheckbox
              v-if="view.selectorVisible"
              :model-value="view.line.selected"
              :disabled="view.selectorDisabled"
              data-testid="port-selected"
              :aria-label="t('production.process_output_table.text_089b06fbebfd', { value1: String(view.line.materialName) })"
              @change="(selected: boolean) => emit('toggle-select', view.line.workflowPortId, selected)"
            />
          </span>

          <span class="sp-io-cell sp-io-product">
            <strong>{{ view.line.materialName }}</strong>
            <span
              v-if="view.specLabel"
              data-testid="output-specification"
              class="sp-output-spec"
            >{{ view.specLabel }}</span>
            <!--
              三态, 不是两态。副产节点在画布上的 kind 仍是 SEMI_FINISHED (刻意没有第 5 个
              kind, 副产与材质分类正交), 所以 `finished` 一个人回答不了「这是不是副产」——
              只按它渲染就会把画布上标成副产的物料显示成「半成品」, 那正是本次要修的缺陷。
            -->
            <CompatTag
              size="small"
              data-testid="output-role-tag"
              :type="view.line.isByproduct ? 'info' : (view.line.finished ? 'success' : 'warning')"
            >
              {{ view.line.isByproduct ? t('production.process_output_table.text_45102696658e') : (view.line.finished ? t('production.process_output_table.text_55bf161cae0a') : t('production.process_output_table.text_763f1c2543bd')) }}
            </CompatTag>
            <span v-if="view.line.batchNumber" class="sp-batch-num">{{ view.line.batchNumber }}</span>
          </span>

          <span class="sp-io-cell" data-testid="output-quantity">
            <span class="sp-inline-input" role="group" :aria-label="t('production.process_output_table.aria_label_0d7143fb4db2')">
              <CompatInputNumber
                v-model="view.line.quantity"
                :min="0"
                :precision="view.quantityPrecision"
                controls-position="right"
                size="small"
                :aria-label="t('production.process_output_table.text_522d10bc999e', { value1: String(view.line.materialName) })"
              />
              <span data-testid="output-unit-readonly" class="sp-fixed-unit">{{ view.unitLabel }}</span>
            </span>
          </span>

          <span class="sp-io-cell sp-io-num">{{ view.yieldText }}</span>

          <!--
            作业时间与人数原本是独立一节, 每条产出在那里再出现一次。并进产出行后品名只出现一次,
            但 data-testid 保留 —— 它标记的是「这条产出的执行事实」, 与摆在哪一节无关。
          -->
          <span class="sp-io-cell sp-io-exec" data-testid="workflow-execution-line">
            <span class="sp-io-exec-field" data-testid="output-start-time">
              <!--
                :editable="false" —— 客户 2026-07-31 (Sheet 第 42 行): 工人能把时间里的
                冒号删掉、或打成全角「：」, 提交后被后端 400 拒。冒号只由选择面板生成,
                和隔壁 WorkHoursTable 的 el-time-select 行为一致。
              -->
              <el-time-picker
                v-model="view.line.startTime"
                value-format="HH:mm"
                format="HH:mm"
                :editable="false"
                :placeholder="t('production.process_output_table.placeholder_df0452285a58')"
                size="small"
                :aria-label="t('production.process_output_table.text_a7204aabe2f5', { value1: String(view.line.materialName) })"
              />
            </span>
            <span class="sp-io-exec-field" data-testid="output-end-time">
              <el-time-picker
                v-model="view.line.endTime"
                value-format="HH:mm"
                format="HH:mm"
                :editable="false"
                :placeholder="t('production.process_output_table.placeholder_7ba2b7fb0c63')"
                size="small"
                :aria-label="t('production.process_output_table.text_bd4987cdb37b', { value1: String(view.line.materialName) })"
              />
            </span>
            <span class="sp-io-exec-field" data-testid="output-worker-count">
              <CompatInputNumber
                v-model="view.line.workerCount"
                :min="1"
                :precision="0"
                controls-position="right"
                size="small"
                :aria-label="t('production.process_output_table.text_51f403d853fa', { value1: String(view.line.materialName) })"
              />
            </span>
            <span class="sp-io-exec-field sp-io-num sp-readonly">{{ view.totalHoursText }} h</span>
          </span>

          <span class="sp-io-cell sp-io-more">
            <UButton color="neutral"
              variant="link"
              size="sm"
              :aria-expanded="detailOpen(view.line.workflowPortId)"
              :title="t('production.process_output_table.text_f99a5bd94765', { value1: String(view.line.materialName) })"
              @click="toggleDetail(view.line.workflowPortId)"
            >
              <span><component :is="detailOpen(view.line.workflowPortId) ? ArrowDown : ArrowRight" /></span>
              {{ t('production.process_output_table.text_45102696658e') }}
            </UButton>
          </span>
        </div>

        <!--
          算不出来时说清楚为什么, 并给一个就地补规格的入口。
          只显示「—」会让人以为是系统坏了, 而实际是缺一个可以当场填的数。
        -->
        <div v-if="view.blocker" class="sp-yield-blocked">
          <span><Warning /></span>
          <span>{{ view.blocker }}</span>
          <UButton variant="link" color="primary" size="sm" @click="emit('open-spec', view.line)">{{ t('production.process_output_table.text_93112c231d6a') }}</UButton>
        </div>

        <div v-show="detailOpen(view.line.workflowPortId)" class="sp-io-detail">
          <div class="sp-io-detail-title">
            {{ view.byproductMode === 'BOUND'
              ? t('production.process_output_table.text_9e66b6ff98e3')
              : t('production.process_output_table.text_552a19a50ae9') }}
          </div>
          <!--
            二选一, 不并存 (同一个事实两份必然漂):
            画布上绑了副产 Cell → 逐条列出, SKU 只读, 只填数量/回收单价;
            没绑 → 沿用原来那对手填字段。
            ⚠️ 多个副产 Cell 时**全部**列出, 不取第一个了事。
          -->
          <div v-if="view.byproductMode === 'BOUND'" class="sp-io-detail-fields" data-testid="byproduct-bound-list">
            <div
              v-for="bp in view.line.boundByproducts"
              :key="bp.workflowPortId"
              class="sp-byproduct-bound"
              data-testid="byproduct-bound-item"
            >
              <!--
                owner 2026-09-01：不良品和副产**一起填**，画布上标注它到底算哪一类。
                两类共用同一块录入区，角色靠这个 tag 逐条区分。
                ⛔ tag 文字不许写成「判废」「不入库」—— 不良品是要入库存着的。
              -->
              <span class="sp-byproduct-name" data-testid="byproduct-bound-name">
                <CompatTag
                  size="small"
                  :type="bp.role === 'DEFECTIVE' ? 'danger' : 'info'"
                  :data-testid="`byproduct-bound-role-${bp.role}`"
                >{{ boundOutputRoleLabel(bp.role) }}</CompatTag>
                <strong>{{ bp.materialName }}</strong>
              </span>
              <label>{{ t('production.process_output_table.text_5e29d121dda0') }}
                <span class="sp-inline-input" role="group" :aria-label="t('production.process_output_table.text_90357c433479', { value1: String(bp.materialName), value2: String(boundOutputRoleLabel(bp.role)) })">
                  <CompatInputNumber
                    v-model="bp.quantity"
                    :min="0"
                    :precision="6"
                    controls-position="right"
                    size="small"
                    :aria-label="t('production.process_output_table.text_75a37a6c324f', { value1: String(bp.materialName), value2: String(boundOutputRoleLabel(bp.role)) })"
                  />
                  <span class="sp-fixed-unit">{{ bp.unit }}</span>
                </span>
              </label>
              <label>{{ t('production.process_output_table.text_dc74ff35d468') }}
                <CompatInputNumber
                  v-model="bp.unitPrice"
                  :min="0"
                  :precision="4"
                  controls-position="right"
                  size="small"
                  :aria-label="t('production.process_output_table.text_466543eaaa0c', { value1: String(bp.materialName), value2: String(boundOutputRoleLabel(bp.role)) })"
                />
              </label>
            </div>
          </div>
          <div v-else class="sp-io-detail-fields">
            <label data-testid="byproduct-quantity">{{ t('production.process_output_table.text_31b3bdd7a791') }}
              <span class="sp-inline-input" role="group" :aria-label="t('production.process_output_table.aria_label_c1f8b5aa42ce')">
                <CompatInputNumber
                  v-model="view.line.byproductQuantity"
                  :min="0"
                  :precision="6"
                  controls-position="right"
                  size="small"
                />
                <span data-testid="byproduct-unit-readonly" class="sp-fixed-unit">{{ view.byproductUnitLabel }}</span>
              </span>
            </label>
            <label data-testid="byproduct-unit-price">{{ t('production.process_output_table.text_0b412ad1cd83') }}
              <CompatInputNumber
                v-model="view.line.byproductUnitPrice"
                :min="0"
                :precision="4"
                controls-position="right"
                size="small"
              />
            </label>
          </div>

          <!--
            回料条目 —— owner 2026-09-01 要求三类**填在同一处**。
            ⛔ 它**不在**上面那个二选一里, 是独立的第三块:
               回料不是这一行的副产明细, 是**另一条产出条目**被搬过来显示,
               值写回它自己的 MultiOutputLine, 提交负载不变。
            ⛔ 只给「数量」没有「回收单价」—— 回料走 semi_finished_inventory
               带移动加权成本进下一批, 不是回收物。
            ⚠️ 用独立 v-if 而不是接进上面的 v-else 链: 接进去会让「有回料 + 手填副产」
               这一种组合里的手填字段整块消失(本轮实测过一次)。
          -->
          <div
            v-if="view.inlineReworkViews.length > 0"
            class="sp-io-detail-fields"
            data-testid="rework-inline-list"
          >
            <div
              v-for="rw in view.inlineReworkViews"
              :key="rw.line.workflowPortId"
              class="sp-byproduct-bound"
              data-testid="rework-inline-item"
            >
              <!--
                14c (2026-11-14): 回料与主产出同在「至少选一个」组时它默认不选用; 原来这里不渲染
                复选框, 填了数量也随 selected=false 被提交过滤掉, 报工成功却不入账。
              -->
              <CompatCheckbox
                v-if="rw.selectorVisible"
                :model-value="rw.line.selected"
                :disabled="rw.selectorDisabled"
                :data-testid="`rework-inline-selected-${rw.line.workflowPortId}`"
                :aria-label="t('production.process_output_table.text_089b06fbebfd', { value1: String(rw.line.materialName) })"
                @change="(selected: boolean) => emit('toggle-select', rw.line.workflowPortId, selected)"
              />
              <span class="sp-byproduct-name">
                <UBadge variant="soft" size="sm" color="warning" data-testid="rework-inline-role">{{ t('production.process_output_table.text_850cad59392d') }}</UBadge>
                <strong>{{ rw.line.materialName }}</strong>
              </span>
              <label>{{ t('production.process_output_table.text_5e29d121dda0') }}
                <span class="sp-inline-input" role="group" :aria-label="t('production.process_output_table.text_f58ebcf02c68', { value1: String(rw.line.materialName) })">
                  <CompatInputNumber
                    v-model="rw.line.quantity"
                    :min="0"
                    :precision="rw.quantityPrecision"
                    controls-position="right"
                    size="small"
                    :data-testid="`rework-inline-quantity-${rw.line.workflowPortId}`"
                    @update:model-value="(quantity: number | null | undefined) => emit('output-quantity-change', rw.line.workflowPortId, quantity ?? null)"
                    :aria-label="t('production.process_output_table.text_c3c5e1d84ef1', { value1: String(rw.line.materialName) })"
                  />
                  <span class="sp-fixed-unit">{{ rw.unitLabel }}</span>
                </span>
              </label>
              <span v-if="rw.line.batchNumber" class="sp-rework-batch">{{ t('production.process_output_table.copy_3a241f8adb1b', { batch: rw.line.batchNumber }) }}</span>
            </div>
          </div>

          <!--
            成本分摊比例与重量提示与「副产怎么录」无关, 所以放在二选一之外 ——
            放进任一分支都会让另一种模式下它凭空消失。
          -->
          <div class="sp-io-detail-fields">
            <label v-if="showCostAllocation" data-testid="cost-allocation-ratio">{{ t('production.process_output_table.text_2aa036bbdc03') }}
              <span
                v-if="view.line.workflowFixedCostShare != null"
                class="sp-io-weight-hint"
                data-testid="cost-allocation-workflow-share"
              >{{ t('production.process_output_table.copy_40517bd4b1f8', { ratio: view.line.workflowFixedCostShare }) }}{{ view.line.costAllocationRatio != null
                && Math.abs(view.line.costAllocationRatio - view.line.workflowFixedCostShare) > 0.01 ? t('production.process_output_table.text_deb85a06fe13') : '' }}</span>
              <CompatInputNumber
                v-model="view.line.costAllocationRatio"
                :min="0"
                :max="100"
                :precision="4"
                controls-position="right"
                size="small"
              />
            </label>
            <span v-if="view.weightHint" class="sp-io-weight-hint">{{ view.weightHint }}</span>
          </div>
        </div>
      </div>
    </div>
  </div>
</template>

<style scoped>
.sp-io { display: flex; flex-direction: column; gap: 8px; }

.sp-io-title {
  display: flex;
  align-items: baseline;
  gap: 10px;
  font-size: 12px;
  font-weight: 600;
  color: var(--cs-text);
}
.sp-io-title b { color: #1677ff; }
.sp-io-title span:last-child {
  color: var(--cs-muted);
  font-weight: 400;
  font-size: 11px;
}

.sp-io-orphan {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 6px 10px;
  border: 1px solid var(--el-color-warning-light-5);
  border-radius: 6px;
  background: var(--el-color-warning-light-9);
  color: var(--el-color-warning-dark-2);
  font-size: 12px;
  line-height: 1.5;
}
.sp-io-orphan .el-icon { flex: none; }

.sp-io-table {
  border: 1px solid var(--cs-border);
  border-radius: 6px;
  overflow-x: auto;
  background: #fff;
}

.sp-io-head,
.sp-io-row {
  display: grid;
  align-items: center;
  gap: 0 10px;
  min-width: 940px;
}

.sp-io-head {
  padding: 7px 10px;
  border-bottom: 1px solid var(--cs-border);
  background: var(--cs-surface-subtle);
  color: var(--cs-muted);
  font-size: 11px;
  font-weight: 600;
}

.sp-io-line { border-top: 1px solid var(--cs-surface-subtle); }
.sp-io-line:first-of-type { border-top: 0; }
.sp-port-unselected { opacity: 0.58; }

.sp-io-row { padding: 7px 10px; }

.sp-io-cell {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  min-width: 0;
  font-size: 12px;
  color: var(--cs-text);
}
.sp-io-num { justify-content: flex-end; font-variant-numeric: tabular-nums; }

.sp-io-product { flex-wrap: wrap; }
.sp-io-product strong { font-size: 13px; }
.sp-output-spec { color: var(--cs-muted); font-size: 12px; }
.sp-batch-num { color: var(--cs-muted); font-size: 11px; }

/*
  作业时间的控件横跨开始/结束/人数/总工时四列。这里显式重复这四个列宽而不是用 subgrid ——
  subgrid 的浏览器下限比这个后台要支持的高, 而这四列本来就是定宽, 显式写死对齐结果完全相同。
  列宽必须与 outputGridTemplate() 的后四列保持一致。
*/
.sp-io-exec {
  grid-column: span 4;
  display: grid;
  grid-template-columns: 120px 120px 92px 86px;
  gap: 0 10px;
}
.sp-io-exec-field { display: inline-flex; align-items: center; min-width: 0; }

.sp-io-more { justify-content: flex-end; }

.sp-required { margin-right: 2px; color: var(--el-color-danger); font-style: normal; font-weight: 700; }

.sp-yield-blocked {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 0 10px 7px;
  font-size: 12px;
  line-height: 1.5;
  color: var(--el-color-warning-dark-2);
}
.sp-yield-blocked .el-icon { flex: none; }

.sp-io-detail {
  padding: 8px 10px 10px;
  border-top: 1px dashed #e9edf3;
  background: #fbfcfe;
}
.sp-io-detail-title { margin-bottom: 6px; color: var(--cs-muted); font-size: 11px; }
.sp-io-detail-fields {
  display: flex;
  flex-wrap: wrap;
  align-items: flex-end;
  gap: 10px 18px;
}
.sp-io-detail-fields > label {
  display: flex;
  flex-direction: column;
  gap: 4px;
  color: var(--cs-muted);
  font-size: 11px;
  font-weight: 600;
}
.sp-io-weight-hint { color: var(--cs-muted); font-size: 11px; }

/* 画布绑定的副产: 一条一行, 品名只读在最左, 数量/单价跟在后面。 */
.sp-byproduct-bound {
  display: flex;
  flex-wrap: wrap;
  align-items: flex-end;
  gap: 8px 16px;
  width: 100%;
  padding: 4px 0;
}
.sp-byproduct-bound + .sp-byproduct-bound { border-top: 1px dashed var(--cs-surface-subtle); }
.sp-rework-batch { color: #8a5a17; font-size: 12px; }
.sp-byproduct-name {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  min-width: 180px;
  padding-bottom: 2px;
  font-size: 12px;
  color: var(--cs-text);
}

.sp-inline-input { display: inline-flex; align-items: center; gap: 4px; }
.sp-fixed-unit {
  display: inline-flex;
  align-items: center;
  min-height: 24px;
  padding: 0 8px;
  border-radius: 4px;
  background: var(--cs-surface-subtle);
  color: var(--cs-muted);
  font-size: 12px;
  white-space: nowrap;
}
.sp-readonly { color: var(--cs-text); font-size: 12px; }

/* 窄屏下让表格自己横向滚动, 不把整页撑宽 */
@media (max-width: 1366px) {
  .sp-io-table { max-width: 100%; }
}
</style>
