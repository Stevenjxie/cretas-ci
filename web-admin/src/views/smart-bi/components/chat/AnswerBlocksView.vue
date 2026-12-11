<script setup lang="ts">
import { computed, ref } from 'vue';
import { i18n } from '@/i18n';
import { cellDisplay, columnHeading, copyAnswerTable, emphasisParts, localizeNumberDisplay, type AnswerBlocks, type AnswerTable, type FollowUp } from './answerBlocks';

const props = defineProps<{
  blocks: AnswerBlocks;
  chartViews?: readonly ('both' | 'chart' | 'table' | undefined)[];
  busy: boolean;
}>();
const emit = defineEmits<{
  view: [index: number, chart: boolean];
  export: [table: AnswerTable, notice: string, sheet: string];
  followUp: [item: FollowUp];
}>();

const { t, locale } = i18n.global;
const views = ref(new Map<number, 'table' | 'chart'>());
const expanded = ref(new Set<AnswerTable>());
const copyStatus = ref<'copied' | 'copyFailed'>();
const copying = ref(false);
const conclusion = computed(() => emphasisParts(props.blocks.conclusion));

function activeView(index: number) {
  return views.value.get(index) ?? props.chartViews?.[index] ?? 'table';
}

function selectView(index: number, next: 'table' | 'chart') {
  if (props.busy || next === activeView(index)) return;
  views.value.set(index, next);
  emit('view', index, next === 'chart');
}

function toggleRows(table: AnswerTable) {
  if (expanded.value.has(table)) expanded.value.delete(table);
  else expanded.value.add(table);
}

function visibleRows(table: AnswerTable) {
  return expanded.value.has(table) ? table.rows : table.rows.slice(0, table.previewRows);
}

function shareBarWidth(cell: AnswerTable['rows'][number][number] | undefined): string | undefined {
  if (cell && typeof cell === 'object' && Number.isFinite(cell.value)) {
    return `${Math.max(0, Math.min(100, cell.value))}%`;
  }
}

async function copy(table: AnswerTable) {
  if (props.busy || copying.value) return;
  copying.value = true;
  copyStatus.value = undefined;
  try {
    await copyAnswerTable(table, t('common.ask.answer.truncated'), locale.value);
    copyStatus.value = 'copied';
  } catch {
    copyStatus.value = 'copyFailed';
  } finally {
    copying.value = false;
  }
}
</script>

<template>
  <section class="answer-blocks" data-testid="ai-answer-blocks">
    <p class="conclusion">
      <template v-for="(part, index) in conclusion" :key="index">
        <strong v-if="part.strong">{{ part.text }}</strong><template v-else>{{ part.text }}</template>
      </template>
    </p>

    <template v-for="(block, index) in blocks.items" :key="index">
      <dl v-if="block.type === 'metrics'" class="metrics" data-testid="answer-metrics">
        <div v-for="(metric, metricIndex) in block.items" :key="metricIndex" class="metric">
          <dt>{{ metric.label }}</dt><dd class="metric-value">{{ localizeNumberDisplay(metric.display, locale) }}</dd>
          <dd v-if="metric.context" class="subtle">{{ metric.context }}</dd>
        </div>
      </dl>
      <div v-else-if="block.type === 'table'" class="table-block" data-testid="answer-table-block">
        <div class="table-actions">
          <div v-if="chartViews?.[index] && activeView(index) !== 'both'" class="view-switch" role="group" :aria-label="t('common.ask.answer.switchView')">
            <UButton :variant="activeView(index) === 'chart' ? 'soft' : 'ghost'" :aria-pressed="activeView(index) === 'chart'" :disabled="busy" @click="selectView(index, 'chart')">{{ t('common.ask.answer.chart') }}</UButton>
            <UButton :variant="activeView(index) === 'table' ? 'soft' : 'ghost'" :aria-pressed="activeView(index) === 'table'" :disabled="busy" @click="selectView(index, 'table')">{{ t('common.ask.answer.table') }}</UButton>
          </div>
          <div class="data-actions">
            <UButton variant="ghost" color="neutral" :disabled="busy || copying" @click="copy(block)">{{ t('common.ask.answer.copy') }}</UButton>
            <UButton variant="ghost" color="neutral" :disabled="busy" @click="emit('export', block, t('common.ask.answer.truncated'), t('common.ask.answer.sheet'))">{{ t('common.ask.answer.export') }}</UButton>
          </div>
        </div>
        <p v-if="copyStatus" class="subtle" role="status">{{ copyStatus === 'copied' ? t('common.ask.answer.copied') : t('common.ask.answer.copyFailed') }}</p>
        <p v-if="block.truncated" class="subtle">{{ t('common.ask.answer.truncated') }}</p>
        <slot v-if="activeView(index) !== 'table'" name="chart" :index="index" :compact="activeView(index) === 'both'" />
        <template v-if="activeView(index) !== 'chart'">
          <div class="responsive-results" :class="{ 'wide-mobile': block.columns.length > 4, 'wide-desktop': block.columns.length > 8 }">
            <table class="result-table">
              <thead>
                <tr>
                  <th v-for="(column, i) in block.columns" :key="i" scope="col" :class="{ numeric: column.kind !== 'text' }">{{ columnHeading(column) }}</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="(row, r) in visibleRows(block)" :key="r">
                  <td v-for="(column, c) in block.columns" :key="c" :class="{ numeric: column.kind !== 'text' }">
                    {{ cellDisplay(row[c] ?? null, column, locale) }}
                    <span v-if="column.kind === 'percent' && shareBarWidth(row[c]) !== undefined"
                      class="share-track" aria-hidden="true">
                      <span :style="{ width: shareBarWidth(row[c]) }"></span>
                    </span>
                  </td>
                </tr>
              </tbody>
            </table>
            <div class="record-list">
              <dl v-for="(row, r) in visibleRows(block)" :key="r" class="record">
                <div v-for="(column, c) in block.columns" :key="c">
                  <dt>{{ columnHeading(column) }}</dt>
                  <dd :class="{ numeric: column.kind !== 'text' }">
                    {{ cellDisplay(row[c] ?? null, column, locale) }}
                    <span v-if="column.kind === 'percent' && shareBarWidth(row[c]) !== undefined"
                      class="share-track" aria-hidden="true">
                      <span :style="{ width: shareBarWidth(row[c]) }"></span>
                    </span>
                  </dd>
                </div>
              </dl>
            </div>
          </div>
          <UButton v-if="block.rows.length > block.previewRows" variant="ghost" color="neutral" :aria-expanded="expanded.has(block)"
            @click="toggleRows(block)">{{ expanded.has(block) ? t('common.ask.answer.collapse') : t('common.ask.answer.show', { count: block.rows.length }) }}</UButton>
        </template>
        <slot v-if="chartViews?.[index] && (chartViews[index] !== 'table' || views.has(index))"
          name="chart-insight" :index="index" :visible="activeView(index) !== 'table'" />
      </div>
      <p v-else-if="block.type === 'note'" class="subtle">{{ block.text }}</p>
      <div v-else-if="block.kind === 'fields'" class="fields">
        <p v-if="block.fields.length">{{ block.title }} · {{ block.fields.join(' · ') }}</p>
        <div v-if="block.followUps?.length" class="follow-ups">
          <UButton v-for="(item, i) in block.followUps" :key="i" variant="outline" color="neutral" :disabled="busy"
            :title="item.label" @click="emit('followUp', item)"><span class="follow-up-label">{{ item.label }}</span></UButton>
        </div>
      </div>
      <details v-else class="answer-details" :data-kind="block.kind">
        <summary>{{ block.title }}</summary>
        <dl v-if="block.kind === 'calculation'">
          <div><dt>{{ t('common.ask.answer.fields') }}</dt><dd>{{ block.fields.join(' · ') }}</dd></div>
          <div><dt>{{ t('common.ask.answer.filter') }}</dt><dd>{{ block.filter }}</dd></div>
          <div><dt>{{ t('common.ask.answer.formula') }}</dt><dd>{{ block.formula }}</dd></div>
          <div><dt>{{ t('common.ask.answer.scope') }}</dt><dd>{{ block.scope }}</dd></div>
          <div v-if="block.dateRange"><dt>{{ t('common.ask.answer.dates') }}</dt><dd>{{ block.dateRange.join(' – ') }}</dd></div>
        </dl>
        <dl v-else>
          <div v-for="(group, i) in block.items" :key="i"><dt>{{ group.label }}</dt><dd>{{ group.values.join(' · ') }}</dd></div>
        </dl>
      </details>
    </template>
  </section>
</template>

<style scoped>
.answer-blocks { display: grid; grid-template-columns: minmax(0, 1fr); gap: 12px; min-width: 0; container-type: inline-size; font-size: 16px; line-height: 1.5; overflow-wrap: anywhere; }
.answer-blocks p, .answer-blocks dl, .answer-blocks dd { margin: 0; }
.conclusion strong, .metric-value { font-variant-numeric: tabular-nums; }
.metrics { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(145px, calc((100% - 8px) / 2)), 1fr)); gap: 8px; }
.metric, .record { padding: 10px 12px; border: 1px solid var(--ui-border); border-radius: 8px; }
.metric dt, .subtle, .answer-details { color: var(--ui-text-muted); font-size: 13px; }
.metric-value { font-size: 20px; font-weight: 650; }
.table-block { min-width: 0; display: grid; justify-items: start; gap: 8px; }
.table-actions, .view-switch, .data-actions, .follow-ups { display: flex; flex-wrap: wrap; align-items: center; gap: 4px; }
.table-actions { width: 100%; justify-content: flex-end; gap: 8px; }
.view-switch { margin-inline-end: auto; }
.table-actions :deep(button), .table-block > :deep(button), .follow-ups :deep(button) { min-height: 40px; min-width: 40px; font-size: 13px; }
.follow-ups { margin-top: 8px; gap: 8px; flex-wrap: nowrap; overflow-x: auto; padding: 3px; }
.follow-ups :deep(button) { flex: 0 0 auto; max-width: 220px; font-size: 16px; }
.follow-up-label { min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.responsive-results, .table-block :deep(.message-chart) { width: 100%; min-width: 0; }
.result-table { width: 100%; table-layout: fixed; border-collapse: collapse; font-size: 13px; text-align: start; }
.result-table th, .result-table td { padding: 7px 8px; text-align: start; border-bottom: 1px solid var(--ui-border); }
.result-table th { background: var(--ui-bg-muted); }
.result-table .numeric, .record .numeric { text-align: end; font-variant-numeric: tabular-nums; }
.share-track { display: block; margin: 3px 0 0 auto; max-width: 100px; height: 4px; background: var(--ui-bg-muted); }
.share-track span { display: block; height: 100%; background: var(--ui-primary); border-radius: inherit; }
.record .share-track { width: 100px; max-width: 100%; }
.record-list, .wide-desktop .result-table { display: none; }
.wide-desktop .record-list { display: grid; gap: 8px; }
.record > div { display: grid; grid-template-columns: minmax(0, 1fr) minmax(0, 2fr); gap: 8px; font-size: 13px; }
.answer-details summary { width: fit-content; min-height: 40px; padding-block: 9px; cursor: pointer; }
.answer-details dl { display: grid; gap: 6px; }
.answer-details dt { font-weight: 650; }
@container (max-width: 420px) {
  .wide-mobile .result-table { display: none; }
  .wide-mobile .record-list { display: grid; gap: 8px; }
  .metric { min-width: 0; padding-inline: 8px; }
  .metric-value { font-size: clamp(16px, 5.5cqi, 20px); white-space: normal; }
  .result-table th, .result-table td { padding-inline: 4px; }
}
</style>
