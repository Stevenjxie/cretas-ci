<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue';
import { useRoute, useRouter } from 'vue-router';
import { ElMessage } from 'element-plus';
import { useAuthStore } from '@/store/modules/auth';
import { usePermissionStore } from '@/store/modules/permission';
import { exportAIReport, generateAIReport, getAIReport, listAIReports } from '@/api/aiReports';
import type { ReportExportFormat } from '@/api/aiReports';
import { formatReportTime, renderReportMarkdown } from './reportMarkdown';
import { markdownToPlainSummary } from '@/utils/markdownPlain';
import type { AIReportDetail, AIReportSummary, OperatingReportType } from '@/api/aiReports';

const auth = useAuthStore();
const permissions = usePermissionStore();
const route = useRoute();
const router = useRouter();
const reports = ref<AIReportSummary[]>([]);
const report = ref<AIReportDetail | null>(null);
const loading = ref(false);
// 首次读取完成前不许显示「暂无报告」: 列表还没回来时空表格会把空态文字露在加载遮罩下面 (E13: 首次打开像没有报告, 刷新才出现)
const loaded = ref(false);
const emptyText = computed(() => (loading.value || !loaded.value) && !error.value ? '报告加载中…' : '暂无报告');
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
let detailSequence = 0;
const labels: Record<string, string> = { daily: '日报', weekly: '周报', monthly: '月报', batch: '批次报告', custom: '自定义报告' };
const dateText = formatReportTime;
const bodyHtml = computed(() => renderReportMarkdown(body.value));
const localDate = (value: Date) => `${value.getFullYear()}-${String(value.getMonth() + 1).padStart(2, '0')}-${String(value.getDate()).padStart(2, '0')}`;
// 列表预览：摘要里常带 Markdown 标记（# ## - **），先转纯文本再取前 80 字。
// 说明列里的取数时间是纳秒 ISO，先格式化为 YYYY-MM-DD HH:mm 再截断（复用详情页的 formatReportTime）。
const stripReportTimes = (text?: string | null) => (text ? formatReportTime(text) : '');
const summaryPreview = (row: AIReportSummary) => markdownToPlainSummary(stripReportTimes(row.failureReason || row.financialSummaryText || row.summaryText), 80) || '打开查看全文';
const failureText = (failure: unknown) => failure instanceof Error ? failure.message : '报告加载失败，请重试。';
async function load() {
  if (!factoryId.value) { error.value = '请先选择工厂。'; reports.value = []; return; }
  const epoch = readEpoch;
  loading.value = true; error.value = ''; reports.value = [];
  try {
    const response = await listAIReports(factoryId.value, filter.value || undefined);
    if (!response.success || !response.data) throw new Error(response.message || '报告列表读取失败。');
    if (epoch === readEpoch) { reports.value = response.data.reports; loaded.value = true; }
  } catch (failure) { if (epoch === readEpoch) { error.value = failureText(failure); loaded.value = true; } }
  finally { if (epoch === readEpoch) loading.value = false; }
}
async function openReport(id: number, updateRoute = true) {
  if (!factoryId.value) return;
  const epoch = readEpoch;
  const sequence = ++detailSequence;
  detailOpen.value = true; detailLoading.value = true; report.value = null; detailError.value = '';
  if (updateRoute) void router.push({ name: 'AnalyticsAIReportDetail', params: { reportId: id } });
  try {
    const response = await getAIReport(factoryId.value, id);
    if (!response.success || !response.data) throw new Error(response.message || '报告详情读取失败。');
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
    if (!response.success || !response.data) throw new Error(response.message || '报告生成请求失败。');
    await load();
    if (response.data.generationStatus === 'FAILED') ElMessage.error(response.data.errorMessage || '生成失败，原因已保存在报告历史中。');
    else ElMessage.success('报告已生成。');
    await openReport(response.data.reportId);
  } catch (failure) { ElMessage.error(failureText(failure)); }
  finally { generating.value = false; }
}
function download() {
  if (!body.value || !report.value) return;
  const url = URL.createObjectURL(new Blob([body.value], { type: 'text/markdown;charset=utf-8' }));
  const anchor = document.createElement('a'); anchor.href = url; anchor.download = `经营报告-${report.value.reportId}.md`; anchor.click();
  URL.revokeObjectURL(url);
}
const exporting = ref<ReportExportFormat | ''>('');
async function exportFile(format: ReportExportFormat) {
  if (!factoryId.value || !report.value || report.value.generationStatus === 'FAILED' || !report.value.success || exporting.value) return;
  exporting.value = format;
  try {
    const blob = await exportAIReport(factoryId.value, report.value.reportId, format);
    const url = URL.createObjectURL(blob);
    const anchor = document.createElement('a'); anchor.href = url; anchor.download = `经营报告-${report.value.reportId}.${format}`; anchor.click();
    URL.revokeObjectURL(url);
  } catch (failure) { ElMessage.error(failureText(failure)); }
  finally { exporting.value = ''; }
}
function rowClick(row: AIReportSummary) { void openReport(row.id); }
function closeDetail() {
  if (route.params.reportId) void router.replace({ name: 'AnalyticsAIReports' });
}
watch(filter, () => void load());
watch(() => route.params.reportId, (id) => { if (id && Number.isSafeInteger(Number(id))) void openReport(Number(id), false); });
watch([factoryId, () => auth.currentRole, () => auth.user?.id], () => { readEpoch += 1; detailSequence += 1; report.value = null; reports.value = []; loaded.value = false; detailOpen.value = false; void load(); });
onMounted(() => { void load(); if (route.params.reportId) void openReport(Number(route.params.reportId), false); });
</script>

<template>
  <section class="report-page">
    <header class="page-heading">
      <div><h1>AI 经营报告</h1><p>按日、周、月查看销售、毛利、应收与存货，保留取数时间和缺失说明。</p></div>
      <el-button :loading="loading" @click="load">刷新报告</el-button>
    </header>
    <el-alert v-if="error" :title="error" type="error" :closable="false" show-icon />
    <div class="report-toolbar">
      <el-select v-model="filter" aria-label="报告类型" style="width: 140px">
        <el-option label="全部报告" value="" /><el-option label="日报" value="daily" />
        <el-option label="周报" value="weekly" /><el-option label="月报" value="monthly" />
      </el-select>
      <div v-if="canGenerate" class="generation-controls">
        <el-select v-model="generationType" aria-label="生成报告类型" style="width: 120px">
          <el-option label="生成日报" value="daily" /><el-option label="生成周报" value="weekly" /><el-option label="生成月报" value="monthly" />
        </el-select>
        <el-date-picker v-model="selectedDate" :type="generationType === 'monthly' ? 'month' : 'date'"
          :placeholder="generationType === 'weekly' ? '选择周起始日' : '选择报告期间'" :clearable="false" />
        <el-button type="primary" :loading="generating" @click="generate">生成报告</el-button>
      </div>
    </div>
    <el-table v-loading="loading" :data="reports" :empty-text="emptyText" @row-click="rowClick">
      <el-table-column label="类型" width="100"><template #default="{ row }">{{ labels[row.reportType] || row.reportType }}</template></el-table-column>
      <el-table-column label="报告期间" min-width="210"><template #default="{ row }">{{ row.periodStart || '—' }} 至 {{ row.periodEnd || '—' }}</template></el-table-column>
      <el-table-column label="状态与说明" min-width="320"><template #default="{ row }">
        <el-tag :type="row.generationStatus === 'FAILED' ? 'danger' : 'success'">{{ row.generationStatus === 'FAILED' ? '生成失败' : '已生成' }}</el-tag>
        <p class="summary">{{ summaryPreview(row) }}</p>
      </template></el-table-column>
      <el-table-column label="生成时间" width="180"><template #default="{ row }">{{ dateText(row.createdAt) }}</template></el-table-column>
      <el-table-column width="100"><template #default="{ row }"><el-button link type="primary" @click.stop="openReport(row.id)">查看全文</el-button></template></el-table-column>
    </el-table>
    <el-dialog v-model="detailOpen" title="经营报告全文" width="min(960px, 95vw)" @closed="closeDetail">
      <div v-loading="detailLoading" class="detail-content">
        <el-alert v-if="detailError" :title="detailError" type="error" :closable="false" show-icon />
        <template v-if="report">
          <p class="detail-time">生成时间：{{ dateText(report.generatedAt) }}</p>
          <el-alert v-if="report.generationStatus === 'FAILED' || !report.success" title="生成失败" :description="report.errorMessage || '报告生成失败，请重新生成。'" type="error" :closable="false" show-icon />
          <div class="report-body ai-answer-markdown" data-testid="report-body" v-html="bodyHtml" />
        </template>
      </div>
      <template #footer><template v-if="body && report && report.success"><el-button type="primary" :loading="exporting === 'pdf'" @click="exportFile('pdf')">导出 PDF</el-button><el-button :loading="exporting === 'pptx'" @click="exportFile('pptx')">导出 PPT</el-button></template><el-button v-if="body" @click="download">下载文本（.md）</el-button><el-button @click="detailOpen = false">关闭</el-button></template>
    </el-dialog>
  </section>
</template>
<style scoped>
.report-page { padding: 24px; }
.page-heading { display: flex; align-items: center; justify-content: space-between; gap: 20px; margin-bottom: 24px; }
h1 { margin: 0 0 8px; font-size: 24px; color: #172c3e; }
.page-heading p, .detail-time { color: #657786; margin: 0; line-height: 1.6; }
.report-toolbar, .generation-controls { display: flex; align-items: center; gap: 12px; }
.report-toolbar { justify-content: space-between; flex-wrap: wrap; margin: 20px 0; }
.summary { white-space: pre-wrap; max-height: 72px; overflow: hidden; color: #526170; line-height: 1.5; }
.detail-content { min-height: 100px; }
.report-body :deep(h1), .report-body :deep(h2), .report-body :deep(h3) { color: #172c3e; }
.report-body { color: #243746; background: #f7f9fa; padding: 20px; border-radius: 8px; }
@media (max-width: 700px) { .page-heading, .generation-controls { align-items: stretch; flex-direction: column; } .report-page { padding: 16px; } }
</style>
