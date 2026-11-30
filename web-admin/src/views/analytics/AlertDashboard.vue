<script setup lang="ts">
/**
 * 生产异常预警看板
 * 提供告警汇总、筛选、确认/解决操作和 AI 根因分析详情
 *
 */
import { ref, onMounted, computed } from 'vue'
import { Refresh } from '@element-plus/icons-vue'
import { get, post } from '@/api/request'
import request from '@/api/request'
import { useAuthStore } from '@/store/modules/auth'
import { usePermissionStore } from '@/store/modules/permission'
import { ElMessage } from 'element-plus'
import { renderAiMarkdown } from '@/utils/aiMarkdown'
import ListEmptyExplain from '@/components/common/ListEmptyExplain.vue'
import { loadErrorText } from '@/utils/listEmptyState'
import { usePageAiContexts } from '@/views/smart-bi/components/analysis/pageAiChat'
import { buildAlertDashboardAiContexts } from './alertDashboardAiContexts'
import ImportReconNotice from '@/views/issues/ImportReconNotice.vue'
import { useT } from '@/i18n-pilot/useT'

const authStore = useAuthStore()
const permissionStore = usePermissionStore()
const factoryId = computed(() => authStore.factoryId)
const canReadRecon = computed(() => !!factoryId.value && (
  permissionStore.canAccess('production') || permissionStore.canAccess('quality') || permissionStore.canAccess('finance')
))
const reconRefresh = ref(0)
const reconWarnings = ref(false)
const { t } = useT()
// 🔴 2026-08-22: 「手动检测」POST /alerts/detect 要 equipment:read_write ⇒
//   finance_manager / operations_coordinator / production_clerk 在数据分析菜单里
//   看得见这个按钮, 点下去必 403。触发设备告警检测是运维动作。
// ⛔ 不放宽后端。⚠️ 看板本身**照常可看** —— 挡的只有这一个触发按钮。
const canTriggerDetection = computed(() => permissionStore.canWrite('equipment'))

// --- State ---
const loading = ref(false)
const loadingAlerts = ref(false)
const alertsError = ref('')
// 「问 AI」上下文：分清汇总/列表「没加载 / 读取失败 / 真的为空」
const summaryLoaded = ref(false)
const summaryError = ref('')
const alertsLoaded = ref(false)
const detecting = ref(false)
const resolving = ref(false)

interface AlertSummary {
  criticalCount?: number
  warningCount?: number
  activeCount?: number
  resolvedToday?: number
}

interface AlertRecord {
  id: number | string
  level: string
  alertType: string
  metricName: string
  description: string
  currentValue: number | null
  baselineValue: number | null
  deviationPercent: number | null
  status: string
  productName?: string
  aiAnalysis?: string
  createdAt: string
  acknowledgedAt?: string
  resolvedAt?: string
  verifiedAt?: string
  resolutionNotes?: string
  autoVerified?: boolean
}

const summary = ref<AlertSummary>({})
const alerts = ref<AlertRecord[]>([])
const totalAlerts = ref(0)
const currentPage = ref(1)
const pageSize = ref(20)
const filterStatus = ref('')
const filterLevel = ref('')
const resolveDialogVisible = ref(false)
const detailDrawerVisible = ref(false)
const selectedAlert = ref<AlertRecord | null>(null)
const resolutionNotes = ref('')

function statusTagType(status: string): string {
  const map: Record<string, string> = {
    ACTIVE: 'danger',
    ACKNOWLEDGED: 'warning',
    RESOLVED: 'success',
    VERIFIED: 'info'
  }
  return map[status] || 'info'
}

function statusLabel(status: string): string {
  const map: Record<string, string> = {
    ACTIVE: '待处理',
    ACKNOWLEDGED: '已确认',
    RESOLVED: '已解决',
    VERIFIED: '已验证'
  }
  return map[status] || status
}

function levelLabel(level: string): string {
  const map: Record<string, string> = {
    CRITICAL: '严重',
    WARNING: '警告',
    INFO: '信息'
  }
  return map[level] || level
}

function alertTypeLabel(type: string): string {
  const map: Record<string, string> = {
    YIELD_DROP: '良率下降',
    COST_SPIKE: '成本飙升',
    QUALITY_ISSUE: '质量问题',
    QUALITY_FAIL: '质检不合格',
    EQUIPMENT_FAILURE: '设备故障',
    OEE_LOW: 'OEE 偏低',
    MATERIAL_SHORTAGE: '原料短缺',
    DELIVERY_DELAY: '交付延迟',
    THRESHOLD_BREACH: '阈值突破'
  }
  return map[type] || type
}

function metricLabel(metric: string): string {
  const map: Record<string, string> = {
    yield_rate: '良率',
    defect_rate: '不良率',
    material_cost: '材料成本',
    labor_cost: '人工成本',
    unit_cost: '单位成本',
    total_cost: '总成本',
    output_quantity: '产出量',
    equipment_utilization: '设备利用率',
    oee: 'OEE',
    quality_pass_rate: '质检合格率'
  }
  return map[metric] || metric
}

async function loadData() {
  if (!factoryId.value) {
    console.error('No factoryId available')
    ElMessage.error('无法获取工厂信息，请重新登录')
    return
  }
  loading.value = true
  summaryError.value = ''
  try {
    const res = await get<AlertSummary>(`/${factoryId.value}/alerts/summary`)
    if (res?.success) {
      summary.value = res.data || {}
    } else {
      summaryError.value = res?.message || '加载告警汇总失败'
      ElMessage.error(res?.message || '加载告警汇总失败')
    }
  } catch (e) {
    console.error('Load alert summary failed:', e)
    summaryError.value = loadErrorText(e, '加载告警汇总失败')
    ElMessage.error('加载告警汇总失败，请稍后重试')
  } finally {
    loading.value = false
    summaryLoaded.value = true
  }
  await loadAlerts()
}

function clearAlertFilters() {
  filterStatus.value = ''
  filterLevel.value = ''
  currentPage.value = 1
  loadAlerts()
}

async function loadAlerts() {
  loadingAlerts.value = true
  alertsError.value = ''
  try {
    const params: Record<string, unknown> = {
      page: currentPage.value - 1,
      size: pageSize.value
    }
    if (filterStatus.value) params.status = filterStatus.value
    if (filterLevel.value) params.level = filterLevel.value

    const res = await get<{ content: AlertRecord[]; totalElements: number }>(
      `/${factoryId.value}/alerts`, { params }
    )
    if (res?.success) {
      const data = res.data || { content: [], totalElements: 0 }
      alerts.value = data.content || []
      totalAlerts.value = data.totalElements || 0
    } else {
      alerts.value = []
      alertsError.value = res?.message || '加载告警列表失败'
      ElMessage.error(alertsError.value)
    }
  } catch (e) {
    console.error('Load alerts failed:', e)
    alerts.value = []
    alertsError.value = loadErrorText(e, '加载告警列表失败')
    ElMessage.error('加载告警列表失败，请稍后重试')
  } finally {
    loadingAlerts.value = false
    alertsLoaded.value = true
  }
}

const STATUS_FILTER_LABEL: Record<string, string> = { ACTIVE: '待处理', ACKNOWLEDGED: '已确认', RESOLVED: '已解决', VERIFIED: '已验证' }
const LEVEL_FILTER_LABEL: Record<string, string> = { CRITICAL: '严重', WARNING: '警告', INFO: '信息' }

usePageAiContexts('生产异常预警', computed(() => buildAlertDashboardAiContexts({
  summary: summary.value,
  summaryLoaded: summaryLoaded.value,
  summaryError: summaryError.value,
  alerts: alerts.value,
  totalAlerts: totalAlerts.value,
  alertsLoaded: alertsLoaded.value,
  alertsError: alertsError.value,
  filterStatusLabel: filterStatus.value ? (STATUS_FILTER_LABEL[filterStatus.value] ?? filterStatus.value) : '',
  filterLevelLabel: filterLevel.value ? (LEVEL_FILTER_LABEL[filterLevel.value] ?? filterLevel.value) : '',
  page: currentPage.value,
  labels: { level: levelLabel, status: statusLabel, alertType: alertTypeLabel, metric: metricLabel },
})))

async function triggerDetection() {
  detecting.value = true
  try {
    const res = await post<{ newAlerts: number }>(`/${factoryId.value}/alerts/detect`, {})
    if (res?.success) {
      ElMessage.success(`检测完成，发现 ${res?.data?.newAlerts || 0} 条新告警`)
      await loadData()
    } else {
      ElMessage.error(res?.message || '检测失败')
    }
  } catch (e) {
    ElMessage.error('检测失败')
  } finally {
    detecting.value = false
  }
}

async function acknowledgeAlert(alert: AlertRecord) {
  try {
    const userId = authStore.user?.id || (authStore.user as { userId?: number | string } | null)?.userId
    if (!userId) {
      ElMessage.error('无法获取当前用户信息')
      return
    }
    // 后端 userId 是 @RequestParam，必须走 query string
    const res = await request.put(
      `/${factoryId.value}/alerts/${alert.id}/acknowledge`,
      null,
      { params: { userId } }
    ) as unknown as { success: boolean; message?: string }
    if (res?.success) {
      ElMessage.success('已确认')
      // Apr 18 2026 bug #49: 原来只刷 summary, 告警列表不更新 -> 用户看到行状态未变以为"没同步"。
      await Promise.all([loadData(), loadAlerts()])
    } else {
      ElMessage.error(res?.message || '操作失败')
    }
  } catch (e) {
    // Interceptor shows specific toast; dedupe fallback
    console.error('[操作失败]', e);
  }
}

function openResolveDialog(alert: AlertRecord) {
  selectedAlert.value = alert
  resolutionNotes.value = ''
  resolveDialogVisible.value = true
}

async function resolveAlert() {
  if (!selectedAlert.value) return
  resolving.value = true
  try {
    const userId = authStore.user?.id || (authStore.user as { userId?: number | string } | null)?.userId
    if (!userId) {
      ElMessage.error('无法获取当前用户信息')
      resolving.value = false
      return
    }
    // 后端 userId 是 @RequestParam（走 query）, resolutionNotes 是 body
    const res = await request.put(
      `/${factoryId.value}/alerts/${selectedAlert.value.id}/resolve`,
      { resolutionNotes: resolutionNotes.value },
      { params: { userId } }
    ) as unknown as { success: boolean; message?: string }
    if (res?.success) {
      ElMessage.success('已解决')
      resolveDialogVisible.value = false
      // Apr 18 2026 bug #49: 同 acknowledgeAlert, 解决后也必须同时刷新列表。
      await Promise.all([loadData(), loadAlerts()])
    } else {
      ElMessage.error(res?.message || '操作失败')
    }
  } catch (e) {
    // Interceptor shows specific toast; dedupe fallback
    console.error('[操作失败]', e);
  } finally {
    resolving.value = false
  }
}

function showDetail(alert: AlertRecord) {
  selectedAlert.value = alert
  detailDrawerVisible.value = true
}

function handlePageChange(page: number) {
  currentPage.value = page
  loadAlerts()
}

onMounted(() => {
  loadData()
})
</script>

<template>
  <div class="alert-dashboard">
    <div class="page-header">
      <h2>生产异常预警</h2>
      <div class="controls">
        <el-button v-if="canTriggerDetection" type="primary" @click="triggerDetection" :loading="detecting">
          手动检测
        </el-button>
        <el-button @click="reconRefresh++; loadData()" :icon="Refresh">刷新</el-button>
      </div>
    </div>

    <ImportReconNotice v-if="canReadRecon" :factory-id="String(factoryId)" :refresh-key="reconRefresh"
      @change="reconWarnings = $event" />

    <!-- Summary Cards -->
    <div class="summary-row" v-loading="loading" empty-text="暂无数据">
      <div class="summary-card critical">
        <div class="summary-count">{{ summary.criticalCount || 0 }}</div>
        <div class="summary-label">严重告警</div>
      </div>
      <div class="summary-card warning">
        <div class="summary-count">{{ summary.warningCount || 0 }}</div>
        <div class="summary-label">警告</div>
      </div>
      <div class="summary-card active">
        <div class="summary-count">{{ summary.activeCount || 0 }}</div>
        <div class="summary-label">待处理</div>
      </div>
      <div class="summary-card resolved">
        <div class="summary-count">{{ summary.resolvedToday || 0 }}</div>
        <div class="summary-label">今日已解决</div>
      </div>
    </div>

    <!-- Filters -->
    <div class="filter-bar">
      <el-select v-model="filterStatus" placeholder="状态筛选" clearable @change="loadAlerts" style="width: 140px">
        <el-option label="待处理" value="ACTIVE" />
        <el-option label="已确认" value="ACKNOWLEDGED" />
        <el-option label="已解决" value="RESOLVED" />
        <el-option label="已验证" value="VERIFIED" />
      </el-select>
      <el-select v-model="filterLevel" placeholder="级别筛选" clearable @change="loadAlerts" style="width: 140px; margin-left: 12px">
        <el-option label="严重" value="CRITICAL" />
        <el-option label="警告" value="WARNING" />
        <el-option label="信息" value="INFO" />
      </el-select>
    </div>

    <!-- Alert List -->
    <el-table :data="alerts" stripe border v-loading="loadingAlerts" style="margin-top: 16px">
      <template #empty>
        <ListEmptyExplain
          illustration="all-clear"
          :load-error="alertsError"
          :filtered="!!filterStatus || !!filterLevel"
          :empty-title="t(canReadRecon && reconWarnings ? 'importRecon.alerts.indicatorEmpty' : 'importRecon.alerts.empty')"
          empty-hint="系统按产能、良品率、OEE 等指标对比基线自动检测，指标偏离才会产生预警；没有预警说明各项指标正常，有权限的账号可点右上角「手动检测」立即检测一次。"
          @retry="loadAlerts"
          @clear-filter="clearAlertFilters"
        />
      </template>
      <el-table-column prop="level" label="级别" width="80">
        <template #default="{ row }">
          <el-tag :type="row.level === 'CRITICAL' ? 'danger' : row.level === 'WARNING' ? 'warning' : 'info'" size="small">
            {{ levelLabel(row.level) }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column prop="alertType" label="类型" width="120">
        <template #default="{ row }">
          {{ alertTypeLabel(row.alertType) }}
        </template>
      </el-table-column>
      <el-table-column prop="metricName" label="指标" width="120">
        <template #default="{ row }">
          {{ metricLabel(row.metricName) }}
        </template>
      </el-table-column>
      <el-table-column prop="description" label="描述" min-width="200" show-overflow-tooltip />
      <el-table-column prop="currentValue" label="当前值" width="100">
        <template #default="{ row }">
          {{ row.currentValue != null ? Number(row.currentValue).toFixed(1) : '-' }}
        </template>
      </el-table-column>
      <el-table-column prop="baselineValue" label="基线值" width="100">
        <template #default="{ row }">
          {{ row.baselineValue != null ? Number(row.baselineValue).toFixed(1) : '-' }}
        </template>
      </el-table-column>
      <el-table-column prop="status" label="状态" width="100">
        <template #default="{ row }">
          <el-tag :type="statusTagType(row.status)" size="small">{{ statusLabel(row.status) }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="时间" width="160">
        <template #default="{ row }">
          {{ row.createdAt ? row.createdAt.replace('T', ' ').substring(0, 19) : '-' }}
        </template>
      </el-table-column>
      <el-table-column label="操作" width="200" fixed="right">
        <template #default="{ row }">
          <el-button v-if="row.status === 'ACTIVE'" type="warning" size="small" @click="acknowledgeAlert(row)">确认</el-button>
          <el-button v-if="row.status === 'ACTIVE' || row.status === 'ACKNOWLEDGED'" type="success" size="small" @click="openResolveDialog(row)">解决</el-button>
          <el-button type="primary" size="small" link @click="showDetail(row)">详情</el-button>
        </template>
      </el-table-column>
    </el-table>

    <!-- Pagination -->
    <el-pagination
      v-if="totalAlerts > pageSize"
      :current-page="currentPage"
      :page-size="pageSize"
      :total="totalAlerts"
      layout="total, prev, pager, next"
      @current-change="handlePageChange"
      style="margin-top: 16px; justify-content: flex-end"
    />

    <!-- Resolve Dialog -->
    <el-dialog v-model="resolveDialogVisible" title="解决告警" width="500px" destroy-on-close>
      <el-input v-model="resolutionNotes" type="textarea" :rows="4" placeholder="请输入解决说明..." />
      <template #footer>
        <el-button @click="resolveDialogVisible = false">取消</el-button>
        <el-button type="primary" @click="resolveAlert" :loading="resolving">确认解决</el-button>
      </template>
    </el-dialog>

    <!-- Detail Drawer -->
    <!-- Apr 18 2026 bug #52 (用户报 "title 与实际数据不符"):
         表格列用了 levelLabel/alertTypeLabel/metricLabel 本地化文本, 但详情
         抽屉直接显示原始枚举码 (如 THRESHOLD_EXCEEDED / CRITICAL), 导致
         用户看表格"严重 · 阈值超标"进详情变"CRITICAL · THRESHOLD_EXCEEDED"
         误以为 title 绑错。统一用 *Label() 函数。 -->
    <el-drawer v-model="detailDrawerVisible" title="告警详情" size="500px">
      <div v-if="selectedAlert" class="alert-detail">
        <div class="detail-row">
          <span class="detail-label">告警类型:</span>
          <span>{{ alertTypeLabel(selectedAlert.alertType) }}</span>
        </div>
        <div class="detail-row">
          <span class="detail-label">级别:</span>
          <el-tag :type="selectedAlert.level === 'CRITICAL' ? 'danger' : 'warning'" size="small">{{ levelLabel(selectedAlert.level) }}</el-tag>
        </div>
        <div class="detail-row">
          <span class="detail-label">指标:</span>
          <span>{{ metricLabel(selectedAlert.metricName) }}</span>
        </div>
        <div class="detail-row">
          <span class="detail-label">当前值:</span>
          <span class="value-bad">{{ selectedAlert.currentValue }}</span>
        </div>
        <div class="detail-row">
          <span class="detail-label">基线值:</span>
          <span>{{ selectedAlert.baselineValue }}</span>
        </div>
        <div class="detail-row">
          <span class="detail-label">偏差:</span>
          <span class="value-bad">{{ selectedAlert.deviationPercent != null ? selectedAlert.deviationPercent.toFixed(1) + '%' : '-' }}</span>
        </div>
        <div class="detail-row" v-if="selectedAlert.productName">
          <span class="detail-label">产品:</span>
          <span>{{ selectedAlert.productName }}</span>
        </div>
        <div class="detail-row">
          <span class="detail-label">描述:</span>
          <span>{{ selectedAlert.description }}</span>
        </div>
        <div v-if="selectedAlert.aiAnalysis" class="ai-analysis-section">
          <h4>AI 根因分析</h4>
          <div class="ai-answer-markdown" v-html="renderAiMarkdown(selectedAlert.aiAnalysis)"></div>
        </div>
        <div class="status-timeline">
          <h4>状态时间线</h4>
          <el-timeline>
            <el-timeline-item :timestamp="selectedAlert.createdAt" type="danger">创建告警</el-timeline-item>
            <el-timeline-item v-if="selectedAlert.acknowledgedAt" :timestamp="selectedAlert.acknowledgedAt" type="warning">已确认</el-timeline-item>
            <el-timeline-item v-if="selectedAlert.resolvedAt" :timestamp="selectedAlert.resolvedAt" type="success">
              已解决{{ selectedAlert.resolutionNotes ? ': ' + selectedAlert.resolutionNotes : '' }}
            </el-timeline-item>
            <el-timeline-item v-if="selectedAlert.verifiedAt" :timestamp="selectedAlert.verifiedAt" type="primary">
              {{ selectedAlert.autoVerified ? '自动验证通过' : '人工验证通过' }}
            </el-timeline-item>
          </el-timeline>
        </div>
      </div>
    </el-drawer>
  </div>
</template>

<style lang="scss" scoped>
.alert-dashboard {
  padding: 20px;
}

.page-header {
  display: flex;
  justify-content: space-between;
  align-items: center;
  margin-bottom: 20px;

  h2 {
    margin: 0;
    font-size: 20px;
    color: #303133;
  }
}

.controls {
  display: flex;
  align-items: center;
  gap: 8px;
}

.summary-row {
  display: grid;
  grid-template-columns: repeat(4, 1fr);
  gap: 16px;
  margin-bottom: 20px;
}

.summary-card {
  padding: 20px;
  border-radius: 12px;
  color: #fff;
  text-align: center;

  &.critical {
    background: linear-gradient(135deg, #ef4444, #dc2626);
  }
  &.warning {
    background: linear-gradient(135deg, #f59e0b, #d97706);
  }
  &.active {
    background: linear-gradient(135deg, #3b82f6, #2563eb);
  }
  &.resolved {
    background: linear-gradient(135deg, #10b981, #059669);
  }
}

.summary-count {
  font-size: 32px;
  font-weight: 700;
}

.summary-label {
  font-size: 14px;
  opacity: 0.9;
  margin-top: 4px;
}

.filter-bar {
  display: flex;
  align-items: center;
}

.alert-detail {
  .detail-row {
    display: flex;
    padding: 8px 0;
    border-bottom: 1px solid #f0f0f0;
  }
}

.detail-label {
  color: #666;
  width: 80px;
  flex-shrink: 0;
}

.value-bad {
  color: #ef4444;
  font-weight: 600;
}

.ai-analysis-section {
  margin-top: 16px;
  padding: 12px;
  background: #f8fafc;
  border-radius: 8px;

  h4 {
    margin: 0 0 8px 0;
    color: #303133;
  }
}

.status-timeline {
  margin-top: 20px;

  h4 {
    margin: 0 0 12px 0;
    color: #303133;
  }
}
</style>
