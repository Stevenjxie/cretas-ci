<script setup lang="ts">
import { CompatInput, CompatOption, CompatSelect } from '@/components/compat';

import { useT } from '@/i18n-pilot/useT';
const { t } = useT();
/**
 * 缺口 06 配比核对: 多主料汇合时, 边填边显示「配方份额 vs 实际份额」, 超出 ±2 个百分点标红并要求选原因。
 * 只负责展示与收集原因; 判定在 ./blendRatio.ts (与后端 BlendRatioCheck 同口径), 提交拦截在父组件。
 */
import { computed } from 'vue';
import { BLEND_REASONS, BLEND_REASON_OTHER, formatPercent, formatPp, type BlendEvaluation } from './blendRatio';

const props = defineProps<{
  evaluation: BlendEvaluation;
  reason: string;
  note: string;
  disabled?: boolean;
}>();

const emit = defineEmits<{
  (e: 'update:reason', value: string): void;
  (e: 'update:note', value: string): void;
}>();

const checked = computed(() => (props.evaluation.status === 'WITHIN' || props.evaluation.status === 'OVER')
  ? props.evaluation
  : null);
const isOver = computed(() => props.evaluation.status === 'OVER');
const isSecret = computed(() => props.evaluation.status === 'SECRET');
</script>

<template>
  <section
    v-if="evaluation.status !== 'NOT_APPLICABLE'"
    class="blend-panel"
    :class="{ 'blend-panel--over': isOver }"
    data-testid="blend-ratio-panel"
    :aria-label="t('production.blend_ratio_panel.aria_label_9c11ecec2fe5')"
  >
    <div class="blend-title">
      <strong>{{ t('production.blend_ratio_panel.text_9c11ecec2fe5') }}</strong>
      <span v-if="checked" class="blend-sub">{{ t('production.blend_ratio_panel.copy_75dd30a423c4', { tolerance: checked.tolerancePp }) }}</span>
    </div>
    <p v-if="evaluation.status === 'SKIPPED'" class="blend-skip" data-testid="blend-ratio-skipped">{{ evaluation.reason }}</p>
    <p v-if="isSecret" class="blend-skip" data-testid="blend-ratio-secret">
      {{ t('production.blend_ratio_panel.text_78b2829d5536') }}
    </p>
    <table v-if="checked" class="blend-table">
      <thead>
        <tr><th>{{ t('production.blend_ratio_panel.text_b844e907f898') }}</th><th>{{ t('production.blend_ratio_panel.text_f25ff1efa238') }}</th><th>{{ t('production.blend_ratio_panel.text_e0ae9a3c77ae') }}</th><th>{{ t('production.blend_ratio_panel.text_51bdd99d5f13') }}</th></tr>
      </thead>
      <tbody>
        <tr
          v-for="line in checked.lines"
          :key="line.id"
          data-testid="blend-ratio-line"
          :class="{ 'blend-line--over': line.over }"
        >
          <td>{{ line.name }}</td>
          <td>{{ formatPercent(line.recipePercent) }}</td>
          <td>{{ formatPercent(line.actualPercent) }}</td>
          <td :data-over="line.over ? 'true' : 'false'">{{ formatPp(line.deviationPp) }}</td>
        </tr>
      </tbody>
    </table>
    <div v-if="isOver || isSecret" class="blend-reason" data-testid="blend-ratio-reason-area">
      <span v-if="isOver" class="blend-reason-label"><i class="sp-required">*</i>{{ t('production.blend_ratio_panel.text_de336d63f1cd') }}</span>
      <span v-else class="blend-sub">{{ t('production.blend_ratio_panel.text_6aaa7d2b4de9') }}</span>
      <CompatSelect
        :model-value="reason"
        :placeholder="t('production.blend_ratio_panel.placeholder_81ae60059a0e')"
        size="small"
        style="width:180px"
        :disabled="disabled"
        data-testid="blend-ratio-reason"
        :aria-label="t('production.blend_ratio_panel.aria_label_e112ec2acf88')"
        @update:model-value="(v: string) => emit('update:reason', v)"
      >
        <CompatOption v-for="r in BLEND_REASONS" :key="r" :label="r" :value="r" />
      </CompatSelect>
      <CompatInput
        v-if="reason === BLEND_REASON_OTHER"
        :model-value="note"
        :placeholder="t('production.blend_ratio_panel.placeholder_ac21602dca15')"
        size="small"
        maxlength="200"
        style="width:260px"
        :disabled="disabled"
        data-testid="blend-ratio-note"
        :aria-label="t('production.blend_ratio_panel.aria_label_27c7b52f156c')"
        @update:model-value="(v: string) => emit('update:note', v)"
      />
    </div>
  </section>
</template>

<style scoped>
.blend-panel {
  border: 1px solid var(--el-border-color-lighter, var(--cs-border));
  border-radius: 6px;
  padding: 8px 12px;
  background: var(--el-fill-color-blank, #fff);
  font-size: 13px;
}
.blend-panel--over {
  border-color: var(--el-color-danger-light-5, #fab6b6);
  background: var(--el-color-danger-light-9, var(--cs-danger-soft));
}
.blend-title { display: flex; gap: 8px; align-items: baseline; margin-bottom: 4px; }
.blend-sub { color: var(--el-text-color-secondary, var(--cs-muted)); font-size: 12px; }
.blend-skip { margin: 0; color: var(--el-text-color-secondary, var(--cs-muted)); }
.blend-table { border-collapse: collapse; }
.blend-table th, .blend-table td { padding: 2px 12px 2px 0; text-align: left; font-variant-numeric: tabular-nums; }
.blend-table th { color: var(--el-text-color-secondary, var(--cs-muted)); font-weight: normal; }
.blend-line--over td { color: var(--el-color-danger, var(--cs-danger)); font-weight: 600; }
.blend-reason { display: flex; flex-wrap: wrap; gap: 8px; align-items: center; margin-top: 6px; }
.blend-reason-label { color: var(--el-color-danger, var(--cs-danger)); }
.sp-required { color: var(--el-color-danger, var(--cs-danger)); font-style: normal; margin-right: 2px; }
</style>
