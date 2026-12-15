<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue';
import { useRoute, useRouter } from 'vue-router';
import { ElMessage } from 'element-plus';
import { i18n } from '@/i18n';
import { useAuthStore } from '@/store/modules/auth';
import { usePermissionStore } from '@/store/modules/permission';
import { exportAIReport, generateAIReport, getAIReport, listAIReports } from '@/api/aiReports';
import type { ReportExportFormat } from '@/api/aiReports';
import { formatReportTime, renderReportMarkdown } from './reportMarkdown';
import { markdownToPlainSummary } from '@/utils/markdownPlain';
import type { AIReportDetail, AIReportSummary, OperatingReportType } from '@/api/aiReports';
import { usePageAiContexts } from '@/views/smart-bi/components/analysis/pageAiChat';
import { smartBiPaths } from '@/router/smartBiNavigation';
import { buildAiReportsAiContexts } from './aiReportsAiContexts';

const { t } = i18n.global;
const auth = useAuthStore();
const permissions = usePermissionStore();
const route = useRoute();
const router = useRouter();
const routeReportId = computed(() => route.query?.reportId ?? route.params.reportId);
const reports = ref<AIReportSummary[]>([]);
const report = ref<AIReportDetail | null>(null);
const latestArchived = ref<AIReportDetail | null>(null);
const latestArchiveSummary = ref('');
const latestArchiveError = ref('');
const loading = ref(false);
// 首次读取完成前不许显示「暂无报告」: 列表还没回来时空表格会把空态文字露在加载遮罩下面 (E13: 首次打开像没有报告, 刷新才出现)
const loaded = ref(false);
const emptyText = computed(() => (loading.value || !loaded.value) && !error.value ? t('common.operatingReport.loading') : t('common.operatingReport.empty'));
const generating = ref(false);
const detailLoading = ref(false);
const error = ref('');
const detailError = ref('');
const filter = ref('');
const generationType = ref<OperatingReportType>('daily');
// 日报默认选昨天：今天还没收盘，生成「今天」的日报只会得到空报告。
// 「昨天无数据时自动取最近有数据的日期」需要后端提供经营数据最近日期接口，前端无现成来源，暂不做。
const defaultReportDate = () => { const d = new Date(); d.setDate(d.getDate() - 1); return d; };
const selectedDate = ref(defaultReportDate());
const detailOpen = ref(false);
const factoryId = computed(() => auth.factoryId);
const canGenerate = computed(() => auth.factoryType === 'FACTORY' && permissions.canViewPrice);
const body = computed(() => report.value?.reportAnalysis ?? report.value?.analysis ?? '');
let readEpoch = 0;
let listSequence = 0;
let detailSequence = 0;
const labels = computed<Record<string, string>>(() => ({
  daily: t('common.operatingReport.daily'), weekly: t('common.operatingReport.weekly'), monthly: t('common.operatingReport.monthly'), batch: t('common.operatingReport.batch'), custom: t('common.operatingReport.custom'),
}));
const dateText = formatReportTime;

// 「问 AI」上下文 (B525)：打开的报告 (类型/期间/正文要点，截断) + 六膳门最新归档 + 列表概况。
usePageAiContexts(() => t('common.operatingReport.title'), computed(() => buildAiReportsAiContexts({
  titles: {
    list: t('common.operatingReport.title'),
    detail: t('common.operatingReport.detail'),
    latestArchive: t('common.operatingReport.latestArchive'),
  },
  typeLabels: labels.value,
  filterLabel: filter.value ? (labels.value[filter.value] ?? filter.value) : t('common.operatingReport.all'),
  reports: reports.value,
  loaded: loaded.value,
  listError: error.value,
  opened: detailOpen.value ? report.value : null,
  openedError: detailOpen.value ? detailError.value : '',
  latestArchived: latestArchived.value ? { detail: latestArchived.value, summary: latestArchiveSummary.value } : null,
})));
const bodyHtml = computed(() => renderReportMarkdown(body.value));
const localDate = (value: Date) => `${value.getFullYear()}-${String(value.getMonth() + 1).padStart(2, '0')}-${String(value.getDate()).padStart(2, '0')}`;
// 列表预览：摘要里常带 Markdown 标记（# ## - **），先转纯文本再取前 80 字。
// 说明列里的取数时间是纳秒 ISO，先格式化为 YYYY-MM-DD HH:mm 再截断（复用详情页的 formatReportTime）。
const stripReportTimes = (text?: string | null) => (text ? formatReportTime(text) : '');
const FAILURE_CODES = new Set(['SOURCE_UNAVAILABLE', 'MODEL_UNAVAILABLE', 'MODEL_OUTPUT_INVALID', 'INVALID_SNAPSHOT', 'GENERATION_FAILED']);
// 失败原因按稳定的 failureCode 取当前界面语言; 历史快照里存的原文是生成时的语言, 不跟随界面。
const failureLabel = (row: AIReportSummary) => (row.failureCode && FAILURE_CODES.has(row.failureCode)
  ? t(`common.operatingReport.failure.${row.failureCode}`) : row.failureReason);
const summaryPreview = (row: AIReportSummary) => markdownToPlainSummary(stripReportTimes(failureLabel(row) || row.financialSummaryText || row.summaryText), 80) || t('common.operatingReport.viewFull');
const failureText = (failure: unknown) => failure instanceof Error ? failure.message : t('common.operatingReport.loadFailed');
async function load() {
  if (!factoryId.value) { error.value = t('common.operatingReport.chooseFactory'); reports.value = []; return; }
  const epoch = readEpoch;
  const sequence = ++listSequence;
  loading.value = true; error.value = ''; reports.value = [];
  try {
    const response = await listAIReports(factoryId.value, filter.value || undefined);
    if (!response.success || !response.data) throw new Error(response.message || t('common.operatingReport.listFailed'));
    if (epoch === readEpoch && sequence === listSequence) {
      reports.value = response.data.reports; loaded.value = true;
      latestArchived.value = null; latestArchiveSummary.value = ''; latestArchiveError.value = '';
      const archiveList = factoryId.value === 'LIUSHANMEN' && filter.value
        ? await listAIReports(factoryId.value)
        : response;
      if (!archiveList.success || !archiveList.data) throw new Error(archiveList.message || t('common.operatingReport.listFailed'));
      if (epoch !== readEpoch || sequence !== listSequence) return;
      const latest = archiveList.data.reports.find(item => item.generationStatus !== 'FAILED');
      if (factoryId.value === 'LIUSHANMEN' && latest) {
        try {
          const detail = await getAIReport(factoryId.value, latest.id);
          if (!detail.success || !detail.data || !detail.data.success) throw new Error(detail.message || t('common.operatingReport.detailFailed'));
          if (epoch === readEpoch && sequence === listSequence) {
            latestArchived.value = detail.data;
            latestArchiveSummary.value = latest.summaryText || latest.financialSummaryText || '';
          }
        } catch (failure) { if (epoch === readEpoch && sequence === listSequence) latestArchiveError.value = failureText(failure); }
      }
    }
  } catch (failure) { if (epoch === readEpoch && sequence === listSequence) { error.value = failureText(failure); loaded.value = true; } }
  finally { if (epoch === readEpoch && sequence === listSequence) loading.value = false; }
}
async function openReport(id: number, updateRoute = true) {
  if (!factoryId.value) return;
  const epoch = readEpoch;
  const sequence = ++detailSequence;
  detailOpen.value = true; detailLoading.value = true; report.value = null; detailError.value = '';
  if (updateRoute) void router.push({ path: smartBiPaths.overview,
    query: { ...route.query, focus: 'report', reportId: id }, hash: route.hash });
  try {
    const response = await getAIReport(factoryId.value, id);
    if (!response.success || !response.data) throw new Error(response.message || t('common.operatingReport.detailFailed'));
    if (epoch === readEpoch && sequence === detailSequence) report.value = response.data;
  } catch (failure) { if (epoch === readEpoch && sequence === detailSequence) detailError.value = failureText(failure); }
  finally { if (epoch === readEpoch && sequence === detailSequence) detailLoading.value = false; }
}
async function generate() {
  if (!factoryId.value || !canGenerate.value || generating.value || !selectedDate.value) return;
  const chosen = selectedDate.value;
  let start = new Date(chosen.getFullYear(), chosen.getMonth(), chosen.getDate());
  let end = new Date(start);
  if (generationType.value === 'monthly') {
    start = new Date(chosen.getFullYear(), chosen.getMonth(), 1);
    end = new Date(chosen.getFullYear(), chosen.getMonth() + 1, 0);
  } else if (generationType.value === 'weekly') end.setDate(end.getDate() + 6);
  generating.value = true;
  try {
    const response = await generateAIReport(factoryId.value, generationType.value, localDate(start), localDate(end));
    if (!response.success || !response.data) throw new Error(response.message || t('common.operatingReport.generateFailed'));
    await load();
    if (response.data.generationStatus === 'FAILED') ElMessage.error(response.data.errorMessage || t('common.operatingReport.failedHistory'));
    else ElMessage.success(t('common.operatingReport.success'));
    await openReport(response.data.reportId);
  } catch (failure) { ElMessage.error(failureText(failure)); }
  finally { generating.value = false; }
}
function downloadName(detail: AIReportDetail, extension: ReportExportFormat | 'md') {
  const base = detail.exportFilename ?? `${t('common.operatingReport.filename')}-${detail.reportId}`;
  return `${base}.${extension}`;
}
function download() {
  if (!body.value || !report.value) return;
  const url = URL.createObjectURL(new Blob([body.value], { type: 'text/markdown;charset=utf-8' }));
  const anchor = document.createElement('a'); anchor.href = url; anchor.download = downloadName(report.value, 'md'); anchor.click();
  URL.revokeObjectURL(url);
}
const exporting = ref<ReportExportFormat | ''>('');
async function exportFile(format: ReportExportFormat) {
  if (!factoryId.value || !report.value || report.value.generationStatus === 'FAILED' || !report.value.success || exporting.value) return;
  const selectedReport = report.value;
  exporting.value = format;
  try {
    const blob = await exportAIReport(factoryId.value, selectedReport.reportId, format);
    const url = URL.createObjectURL(blob);
    const anchor = document.createElement('a'); anchor.href = url; anchor.download = downloadName(selectedReport, format); anchor.click();
    URL.revokeObjectURL(url);
  } catch (failure) { ElMessage.error(failureText(failure)); }
  finally { exporting.value = ''; }
}
function rowClick(row: AIReportSummary) { void openReport(row.id); }
function closeDetail() {
  if (routeReportId.value) void router.replace({ path: smartBiPaths.overview,
    query: { ...route.query, focus: 'report', reportId: undefined }, hash: route.hash });
}
watch(filter, () => void load());
watch(routeReportId, (id) => {
  if (id && Number.isSafeInteger(Number(id))) void openReport(Number(id), false);
  else { detailSequence += 1; detailOpen.value = false; }
});
watch([factoryId, () => auth.currentRole, () => auth.user?.id], () => { readEpoch += 1; detailSequence += 1; report.value = null; latestArchived.value = null; latestArchiveSummary.value = ''; reports.value = []; loaded.value = false; detailOpen.value = false; void load(); });
onMounted(() => {
  void load();
  const id = routeReportId.value;
  if (id && Number.isSafeInteger(Number(id))) void openReport(Number(id), false);
});
</script>

<template>
  <section class="report-page">
    <header class="page-heading">
      <div><h1>{{ t('common.operatingReport.title') }}</h1><p>{{ t('common.operatingReport.description') }}</p></div>
      <el-button :loading="loading" @click="load">{{ t('common.operatingReport.refresh') }}</el-button>
    </header>
    <el-alert v-if="error" :title="error" type="error" :closable="false" show-icon />
    <section v-if="factoryId === 'LIUSHANMEN' && loaded && !error" data-testid="latest-archive">
      <h2>{{ t('common.operatingReport.latestArchive') }}</h2>
      <el-alert v-if="latestArchiveError" :title="latestArchiveError" type="error" :closable="false" />
      <template v-else-if="latestArchived">
        <div v-if="latestArchiveSummary" class="report-body ai-answer-markdown" data-testid="archive-summary" v-html="renderReportMarkdown(latestArchiveSummary)" />
        <div class="report-body ai-answer-markdown" data-testid="archive-body" v-html="renderReportMarkdown(latestArchived.reportAnalysis ?? latestArchived.analysis ?? '')" />
      </template>
      <p v-else-if="!loading">{{ t('common.operatingReport.notGenerated') }}</p>
    </section>
    <div class="report-toolbar">
      <el-select v-model="filter" :aria-label="t('common.operatingReport.type')" :placeholder="t('common.operatingReport.all')" class="report-filter">
        <el-option :label="t('common.operatingReport.all')" value="" /><el-option :label="t('common.operatingReport.daily')" value="daily" />
        <el-option :label="t('common.operatingReport.weekly')" value="weekly" /><el-option :label="t('common.operatingReport.monthly')" value="monthly" />
      </el-select>
      <div v-if="canGenerate" class="generation-controls">
        <el-select v-model="generationType" :aria-label="t('common.operatingReport.generationType')" class="generation-type">
          <el-option :label="t('common.operatingReport.generateDaily')" value="daily" /><el-option :label="t('common.operatingReport.generateWeekly')" value="weekly" /><el-option :label="t('common.operatingReport.generateMonthly')" value="monthly" />
        </el-select>
        <el-date-picker v-model="selectedDate" :type="generationType === 'monthly' ? 'month' : 'date'"
          :placeholder="generationType === 'weekly' ? t('common.operatingReport.weekStart') : t('common.operatingReport.selectPeriod')" :clearable="false" />
        <el-button type="primary" :loading="generating" @click="generate">{{ t('common.operatingReport.generate') }}</el-button>
      </div>
    </div>
    <el-table v-loading="loading" :data="reports" :empty-text="emptyText" :scrollbar-tabindex="0" scrollbar-always-on @row-click="rowClick">
      <el-table-column :label="t('common.operatingReport.type')" width="144"><template #default="{ row }">{{ labels[row.reportType] || row.reportType }}</template></el-table-column>
      <el-table-column :label="t('common.operatingReport.period')" min-width="210"><template #default="{ row }">{{ t('common.operatingReport.range', { start: row.periodStart || '—', end: row.periodEnd || '—' }) }}</template></el-table-column>
      <el-table-column :label="t('common.operatingReport.status')" min-width="320"><template #default="{ row }">
        <el-tag :type="row.generationStatus === 'FAILED' ? 'danger' : 'success'">{{ row.generationStatus === 'FAILED' ? t('common.operatingReport.failed') : t('common.operatingReport.generated') }}</el-tag>
        <p class="summary">{{ summaryPreview(row) }}</p>
      </template></el-table-column>
      <el-table-column :label="t('common.operatingReport.createdAt')" width="180"><template #default="{ row }">{{ dateText(row.createdAt) }}</template></el-table-column>
      <el-table-column width="152"><template #default="{ row }"><el-button link type="primary" @click.stop="openReport(row.id)">{{ t('common.operatingReport.view') }}</el-button></template></el-table-column>
    </el-table>
    <el-dialog v-model="detailOpen" class="operating-report-dialog" :title="t('common.operatingReport.detail')" width="min(960px, calc(100vw - 24px))" @closed="closeDetail">
      <div v-loading="detailLoading" class="detail-content">
        <el-alert v-if="detailError" :title="detailError" type="error" :closable="false" show-icon />
        <template v-if="report">
          <p class="detail-time">{{ t('common.operatingReport.createdAtValue', { date: dateText(report.generatedAt) }) }}</p>
          <el-alert v-if="report.generationStatus === 'FAILED' || !report.success" :title="t('common.operatingReport.failed')" :description="report.errorMessage || t('common.operatingReport.failedDetail')" type="error" :closable="false" show-icon />
          <div class="report-body ai-answer-markdown" data-testid="report-body" v-html="bodyHtml" />
        </template>
      </div>
      <template #footer>
        <div class="report-actions">
          <template v-if="body && report && report.success">
            <el-button type="primary" :loading="exporting === 'pdf'" @click="exportFile('pdf')">{{ t('common.operatingReport.exportPdf') }}</el-button>
            <el-button :loading="exporting === 'pptx'" @click="exportFile('pptx')">{{ t('common.operatingReport.exportPpt') }}</el-button>
          </template>
          <el-button v-if="body" @click="download">{{ t('common.operatingReport.download') }}</el-button>
          <el-button @click="detailOpen = false">{{ t('common.operatingReport.close') }}</el-button>
        </div>
      </template>
    </el-dialog>
  </section>
</template>
<style scoped>
.report-page { padding: 24px; min-width: 0; }
.page-heading { display: flex; align-items: center; justify-content: space-between; gap: 20px; margin-bottom: 24px; }
h1 { margin: 0 0 8px; font-size: 24px; color: #172c3e; }
.page-heading p, .detail-time { color: #657786; margin: 0; line-height: 1.6; }
.report-toolbar, .generation-controls { display: flex; align-items: center; gap: 12px; flex-wrap: wrap; min-width: 0; }
.report-toolbar { justify-content: space-between; margin: 20px 0; }
.report-filter { width: min(180px, 100%); }
.generation-type { width: min(200px, 100%); }
.generation-controls :deep(.el-date-editor) { max-width: 100%; }
.report-page :deep(:is(.el-button, .el-select__wrapper, .el-date-editor)),
.report-actions :deep(.el-button) { min-height: 40px; min-width: 40px; }
.summary { white-space: pre-wrap; max-height: 72px; overflow: hidden; color: #526170; line-height: 1.5; }
.detail-content { min-height: 100px; }
.report-body :deep(h1), .report-body :deep(h2), .report-body :deep(h3) { color: #172c3e; }
.report-body { color: #243746; background: #f7f9fa; padding: 20px; border-radius: 8px; }
.report-actions { display: flex; flex-wrap: wrap; gap: 8px; justify-content: flex-end; }
.report-actions :deep(.el-button) {
  margin: 0;
  max-width: 100%;
  height: auto;
  white-space: normal;
  overflow-wrap: anywhere;
}
:global(.operating-report-dialog .el-dialog__headerbtn) { width: 44px; height: 44px; }
:global(.operating-report-dialog .el-dialog__body) { overflow-y: auto; min-height: 0; }
@media (max-width: 700px) {
  .page-heading { align-items: flex-start; flex-direction: column; gap: 8px; margin-bottom: 12px; }
  .report-page { padding: 12px; }
  .report-toolbar, .generation-controls { gap: 8px; }
  .report-toolbar { margin-block: 12px; }
  .report-body { padding: 12px; }
  .report-body :deep(table) { display: block; max-width: 100%; overflow-x: auto; }
  .report-body :deep(:is(th, td)) { min-width: 5rem; }
  :global(.operating-report-dialog) {
    display: flex;
    flex-direction: column;
    max-height: calc(100dvh - 24px);
    margin-block: 12px;
  }
}
</style>
