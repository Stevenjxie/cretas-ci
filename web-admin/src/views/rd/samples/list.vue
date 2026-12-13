<script setup lang="ts">
import { CompatButton, CompatDatePicker, CompatDialog, CompatEmpty, CompatForm, CompatFormItem, CompatInput, CompatInputNumber, CompatOption, CompatPagination, CompatRadioButton, CompatRadioGroup, CompatSelect, CompatTable, CompatTableColumn, CompatTag } from '@/components/compat';
import { useCompatMessages } from '@/components/compat/messages';
const { ElMessage, ElMessageBox } = useCompatMessages();
import { useT } from '@/i18n-pilot/useT';
const { t } = useT();

import ClayIllustration from '@/components/common/ClayIllustration.vue';
import ListEmptyExplain from '@/components/common/ListEmptyExplain.vue';
import { ref, computed, onMounted, onBeforeUnmount, watch } from 'vue';
import { useAuthStore } from '@/store/modules/auth';
import { usePermissionStore } from '@/store/modules/permission';
import { get, post } from '@/api/request';

import { Search, Refresh, PriceTag } from '@element-plus/icons-vue';
import { useRouter } from 'vue-router';
import type { TableRow } from '@/types/api';
import { toDateString } from '@/utils/dateFormat';

const router = useRouter();

const authStore = useAuthStore();
const permissionStore = usePermissionStore();
const factoryId = computed(() => authStore.factoryId);
const canWrite = computed(() => permissionStore.canWrite('rd'));
const canViewPrice = computed(() => permissionStore.canViewPrice);
const currentUser = computed(() => {
  const u = authStore.user;
  return (u as TableRow)?.fullName || (u as TableRow)?.username || '';
});

const loading = ref(false);
const tableData = ref<TableRow[]>([]);
// page 是 0-based (后端 Spring Pageable; 同文件 reset 用 0, el-pagination current-page 用 page+1).
// 初值之前误写成 1 → 首屏发 page=1 给后端 = 取第 2 页 → 样品全在第 0 页时首屏空白 (所有工厂都中).
const pagination = ref({ page: 0, size: 20, total: 0 });
const activeTab = ref('samples');

// 搜索筛选
const searchForm = ref({ customerName: '', status: '', name: '' });

const sampleStatusMap: Record<string, { text: string; type: string }> = {
  DRAFT: { get text() { return t('rd.samples.awaitingDevelopment'); }, type: 'info' },
  IN_PROGRESS: { get text() { return t('rd.samples.inDevelopment'); }, type: '' },
  TESTING: { get text() { return t('rd.samples.sampleSent'); }, type: 'warning' },
  SUBMITTED: { get text() { return t('rd.samples.pendingReview'); }, type: 'warning' },
  APPROVED: { get text() { return t('rd.samples.sampleApproved'); }, type: 'success' },
  REJECTED: { get text() { return t('rd.samples.sampleRejected'); }, type: 'danger' },
};

const requestStatusMap: Record<string, { text: string; type: string }> = {
  SUBMITTED: { get text() { return t('rd.samples.awaitingAssignment'); }, type: 'warning' },
  ASSIGNED: { get text() { return t('rd.samples.assigned'); }, type: '' },
  IN_PROGRESS: { get text() { return t('rd.samples.inProgress'); }, type: '' },
  COMPLETED: { get text() { return t('rd.samples.completed'); }, type: 'success' },
  CANCELLED: { get text() { return t('rd.samples.cancelled'); }, type: 'info' },
};

async function loadData() {
  if (!factoryId.value) return;
  loading.value = true;
  try {
    const endpoint = activeTab.value === 'requests' ? 'requests' : activeTab.value === 'quotations' ? 'quotations' : 'samples';
    const params: TableRow = { page: pagination.value.page, size: pagination.value.size };
    if (activeTab.value === 'samples') {
      if (searchForm.value.status) params.status = searchForm.value.status;
      if (searchForm.value.customerName) params.customerName = searchForm.value.customerName;
      if (searchForm.value.name) params.name = searchForm.value.name;
    }
    const res = await get(`/${factoryId.value}/rd/${endpoint}`, { params });
    if (res.success) {
      let items = res.data.content || [];
      // 前端筛选（后端不支持customerName/name参数时的fallback）
      if (activeTab.value === 'samples') {
        if (searchForm.value.customerName) {
          const kw = searchForm.value.customerName.toLowerCase();
          items = items.filter((r: TableRow) => String(r.customerName || '').toLowerCase().includes(kw));
        }
        if (searchForm.value.name) {
          const kw = searchForm.value.name.toLowerCase();
          items = items.filter((r: TableRow) => String(r.name || '').toLowerCase().includes(kw));
        }
      }
      tableData.value = items;
      pagination.value.total = res.data.totalElements || 0;
    }
  } catch { /* axios interceptor already displayed error toast */ }
  finally { loading.value = false; }
}

function switchTab(tab: string) {
  activeTab.value = tab;
  searchForm.value = { customerName: '', status: '', name: '' };
  pagination.value.page = 0;
  loadData();
}

function handleSearch() {
  pagination.value.page = 0;
  loadData();
}

function resetSearch() {
  searchForm.value = { customerName: '', status: '', name: '' };
  pagination.value.page = 0;
  loadData();
}

// 样品操作
async function handleSampleAction(id: string, action: string) {
  const labels: Record<string, string> = { submit: t('rd.samples.submitForReview'), approve: t('rd.samples.approve'), reject: t('rd.samples.reject') };
  try {
    if (action === 'reject') {
      const { value: notes } = await ElMessageBox.prompt(t('rd.samples_list.message_70f54f6d21e4'), t('rd.samples_list.message_089e6ed3f55f'));
      await post(`/${factoryId.value}/rd/samples/${id}/reject`, { notes });
    } else if (action === 'approve') {
      const { value: notes } = await ElMessageBox.prompt(t('rd.samples_list.message_784aa3146be4'), t('rd.samples_list.message_70328c527b65'), { inputValue: '', inputValidator: () => true });
      await post(`/${factoryId.value}/rd/samples/${id}/approve`, { notes: notes || '' });
    } else {
      await ElMessageBox.confirm(t('rd.samples.confirmAction', { v0: labels[action] }), t('rd.samples_list.message_36f33adaf094'));
      await post(`/${factoryId.value}/rd/samples/${id}/${action}`);
    }
    ElMessage.success(t('rd.samples.actionCompleted', { v0: labels[action] }));
    loadData();
  } catch (e) { /* axios interceptor handles API errors; cancel from MessageBox is silent */ }
}

// 新建研发需求弹窗
const requestDialogVisible = ref(false);
const requestForm = ref({ customerName: '', customerContact: '', requirements: '', urgency: 'MEDIUM' });
const submitting = ref(false);

async function handleCreateRequest() {
  if (!requestForm.value.customerName || !requestForm.value.requirements) {
    ElMessage.warning(t('rd.samples_list.message_f8a356a6d200')); return;
  }
  submitting.value = true;
  try {
    const res = await post(`/${factoryId.value}/rd/requests`, requestForm.value);
    if (res.success) {
      ElMessage.success(t('rd.samples_list.message_2cd2982c5b5a'));
      requestDialogVisible.value = false;
      switchTab('requests');
    }
  } catch { /* axios interceptor already displayed error toast */ }
  finally { submitting.value = false; }
}

// 新建样品弹窗
const sampleDialogVisible = ref(false);
const sampleForm = ref({
  rdRequestId: '',
  customerName: '',
  name: '',
  specification: '',
  productLevel: '',
  salesperson: '',
  storageMethod: '',
});

// 业务员列表
const salespersonList = ref<TableRow[]>([]);

async function loadSalespersons() {
  if (!factoryId.value) return;
  try {
    // 🔴 2026-08-22: 改调只读名录(选负责人不需要 hr 权限)。
    // ⚠️ 下一行本来就兼容数组/分页两种形态, 无需再改。
    const res = await get(`/${factoryId.value}/users/directory`);
    if (res.success && res.data) {
      salespersonList.value = Array.isArray(res.data) ? res.data : res.data.content || [];
    }
  } catch { /* optional */ }
}

// Rule 3: 研发需求关联改 el-select
interface RdRequestOption { id: string; label: string }
const rdRequestOptions = ref<RdRequestOption[]>([]);
const rdRequestOptionsLoading = ref(false);

async function loadRdRequestOptions() {
  if (!factoryId.value || rdRequestOptions.value.length > 0) return;
  rdRequestOptionsLoading.value = true;
  try {
    const res = await get(`/${factoryId.value}/rd/requests`, { params: { size: 200, page: 0 } });
    if (res.success && res.data) {
      const rows: TableRow[] = res.data.content ?? (Array.isArray(res.data) ? res.data : []);
      rdRequestOptions.value = rows.map((r) => ({
        id: String(r.id),
        label: `${r.requestNumber || r.id} — ${r.customerName || r.customer || ''}`.trim().replace(/—\s*$/, ''),
      }));
    }
  } catch { /* optional */ }
  finally { rdRequestOptionsLoading.value = false; }
}

// D13: Dirty form guard — warn user before leaving with unsaved changes
const isDirty = ref(false);
watch([requestDialogVisible, sampleDialogVisible], ([req, smp]) => { isDirty.value = req || smp; });
function handleBeforeUnload(e: BeforeUnloadEvent) {
  if (isDirty.value) { e.preventDefault(); e.returnValue = ''; }
}
onMounted(() => {
  loadData(); loadSalespersons();
  window.addEventListener('beforeunload', handleBeforeUnload);
});
onBeforeUnmount(() => { window.removeEventListener('beforeunload', handleBeforeUnload); });

async function handleCreateSample() {
  if (!sampleForm.value.name) { ElMessage.warning(t('rd.samples_list.message_1af10e9b0d56')); return; }
  submitting.value = true;
  try {
    const res = await post(`/${factoryId.value}/rd/samples`, sampleForm.value);
    if (res.success) {
      ElMessage.success(t('rd.samples_list.message_980e8abdf3bd'));
      sampleDialogVisible.value = false;
      switchTab('samples');
    }
  } catch { /* axios interceptor already displayed error toast */ }
  finally { submitting.value = false; }
}

// ==================== R14: 价位选料 ====================
// GET /rd/materials/suggest-by-price?minPrice=&maxPrice=
const r14PanelVisible = ref(false);
const r14MinPrice = ref<number | null>(null);
const r14MaxPrice = ref<number | null>(null);
const r14Loading = ref(false);
const r14Results = ref<TableRow[]>([]);

async function fetchR14Suggestions() {
  if (!factoryId.value) return;
  r14Loading.value = true;
  r14Results.value = [];
  try {
    const params: Record<string, number> = {};
    if (r14MinPrice.value != null) params.minPrice = r14MinPrice.value;
    if (r14MaxPrice.value != null) params.maxPrice = r14MaxPrice.value;
    const res = await get(`/${factoryId.value}/rd/materials/suggest-by-price`, { params });
    if (res.success) {
      r14Results.value = Array.isArray(res.data) ? res.data : [];
    } else {
      ElMessage.error(res.message || t('rd.samples_list.message_0020b5910b19'));
    }
  } catch { /* axios interceptor shows toast */ }
  finally { r14Loading.value = false; }
}

// 追踪记录
const trackingDialogVisible = ref(false);
const trackingSampleId = ref('');
const trackingRecords = ref<{ date: string; content: string; attachment: string; recorder: string }[]>([]);
const newTracking = ref({ date: toDateString(new Date()), content: '', attachment: '', recorder: '' });

async function openTrackingDialog(row: TableRow) {
  trackingSampleId.value = String(row.id);
  trackingRecords.value = [];
  newTracking.value = { date: toDateString(new Date()), content: '', attachment: '', recorder: String(currentUser.value) };
  trackingDialogVisible.value = true;

  // P1-8: 优先从新 tracking_records 表读取
  try {
    const res = await get(`/${factoryId.value}/rd/samples/${row.id}/tracking-records`);
    if (res.success && Array.isArray(res.data) && res.data.length > 0) {
      trackingRecords.value = (res.data as TableRow[]).map((r) => ({
        date: r.recordedAt ? String(r.recordedAt).slice(0, 10) : '',
        content: String(r.content || ''),
        attachment: String(r.attachmentUrl || ''),
        recorder: String(r.recordedByName || r.recordedBy || ''),
      }));
      return;
    }
  } catch { /* ignore, fall through to legacy */ }

  // 兜底: legacy progressNotes JSON (向后兼容)
  try {
    const notes = row.progressNotes ? JSON.parse(String(row.progressNotes)) : [];
    trackingRecords.value = (notes as Record<string, string>[]).map((n) => ({
      date: n.time || n.date || '',
      content: n.note || n.content || '',
      attachment: n.photoUrl || n.attachment || '',
      recorder: n.recorder || '',
    }));
  } catch { trackingRecords.value = []; }
}

async function addTrackingRecord() {
  if (!newTracking.value.content) { ElMessage.warning(t('rd.samples_list.message_8ee79c642eb1')); return; }
  submitting.value = true;
  try {
    const res = await post(`/${factoryId.value}/rd/samples/${trackingSampleId.value}/progress`, {
      note: newTracking.value.content,
      photoUrl: newTracking.value.attachment || null,
      recorder: newTracking.value.recorder || String(currentUser.value),
      date: newTracking.value.date,
    });
    if (res.success) {
      ElMessage.success(t('rd.samples_list.message_9cc2bc6eaa58'));
      trackingRecords.value.push({ ...newTracking.value });
      newTracking.value = { date: toDateString(new Date()), content: '', attachment: '', recorder: String(currentUser.value) };
      loadData();
    } else { ElMessage.error(res.message || t('rd.samples_list.message_2ca15f1e2bb7')); }
  } catch { /* axios interceptor already displayed error toast */ }
  finally { submitting.value = false; }
}
</script>

<template>
  <div class="page-wrapper" v-loading="loading">
    <UCard >
      <template #header>
        <div style="display:flex;justify-content:space-between;align-items:center">
          <div style="display:flex;gap:12px;align-items:center">
            <ClayIllustration name="module-rnd" :width="64" :height="48" />
            <span style="font-size:16px;font-weight:600">{{ t('rd.samples_list.text_861510702694') }}</span>
            <CompatRadioGroup v-model="activeTab" @change="(value) => switchTab(String(value))" size="small">
              <CompatRadioButton value="requests">{{ t('rd.samples_list.text_bd79ddeff753') }}</CompatRadioButton>
              <CompatRadioButton value="samples">{{ t('rd.samples_list.text_caa37e4b720b') }}</CompatRadioButton>
              <CompatRadioButton value="quotations">{{ t('rd.samples_list.text_72d7fd3cd9f4') }}</CompatRadioButton>
            </CompatRadioGroup>
          </div>
          <div style="display:flex;gap:8px" v-if="canWrite">
            <UButton v-if="activeTab === 'requests'" color="primary" @click="requestDialogVisible = true">{{ t('rd.samples_list.action_cbe79e01aee3') }}</UButton>
            <UButton v-if="activeTab === 'samples'" color="primary" @click="sampleDialogVisible = true">{{ t('rd.samples_list.action_a5af5dc0545d') }}</UButton>
          </div>
        </div>
      </template>

      <!-- 样品搜索栏 -->
      <div v-if="activeTab === 'samples'" style="display:flex;gap:8px;margin-bottom:16px;flex-wrap:wrap">
        <CompatInput v-model="searchForm.name" :placeholder="t('rd.samples_list.placeholder_7537a030f007')" clearable style="width:180px" :prefix-icon="Search" @keyup.enter="handleSearch" />
        <CompatInput v-model="searchForm.customerName" :placeholder="t('rd.samples_list.placeholder_2cbab13565d8')" clearable style="width:160px" @keyup.enter="handleSearch" />
        <CompatSelect v-model="searchForm.status" :placeholder="t('rd.samples_list.placeholder_2b200a85b94a')" clearable style="width:140px" @change="handleSearch">
          <CompatOption v-for="(v, k) in sampleStatusMap" :key="k" :label="v.text" :value="k" />
        </CompatSelect>
        <CompatButton type="primary" :icon="Search" @click="handleSearch">{{ t('rd.samples_list.action_44ce7ae909bb') }}</CompatButton>
        <CompatButton :icon="Refresh" @click="resetSearch">{{ t('rd.samples_list.action_cb5d682bac3d') }}</CompatButton>
        <!-- R14: 价位选料入口 -->
        <CompatButton :icon="PriceTag" @click="r14PanelVisible = !r14PanelVisible" :type="r14PanelVisible ? 'primary' : ''" plain>
          {{ t('rd.samples_list.action_4e0ada9307a7') }}
        </CompatButton>
      </div>

      <!-- R14: 价位推荐选料面板 -->
      <el-collapse-transition>
        <div v-if="activeTab === 'samples' && r14PanelVisible" style="margin-bottom:16px">
          <UCard  style="background:#fafafa">
            <div style="display:flex;gap:8px;align-items:center;flex-wrap:wrap">
              <span style="font-size:13px;color:#606266">{{ t('rd.samples_list.text_ff375ebfa692') }}</span>
              <CompatInputNumber
                v-model="r14MinPrice"
                :min="0"
                :precision="2"
                :step="1"
                :placeholder="t('rd.samples_list.placeholder_84ad7ef98927')"
                style="width:150px"
                controls-position="right"
              />
              <span style="color:#909399">—</span>
              <CompatInputNumber
                v-model="r14MaxPrice"
                :min="0"
                :precision="2"
                :step="1"
                :placeholder="t('rd.samples_list.placeholder_c0946677db70')"
                style="width:150px"
                controls-position="right"
              />
              <CompatButton type="primary" :loading="r14Loading" :icon="PriceTag" @click="fetchR14Suggestions">{{ t('rd.samples_list.action_93123421e1a4') }}</CompatButton>
              <UButton color="neutral" variant="outline" @click="r14Results = []; r14MinPrice = null; r14MaxPrice = null">{{ t('rd.samples_list.action_1ef3de06b32e') }}</UButton>
            </div>
            <div v-if="r14Results.length > 0" style="margin-top:12px">
              <CompatTable :data="r14Results" border size="small" max-height="240">
                <CompatTableColumn prop="code" :label="t('rd.samples_list.label_e66883ffd17e')" width="120" />
                <CompatTableColumn prop="name" :label="t('rd.samples_list.label_a27f31ef6fa4')" min-width="140" />
                <CompatTableColumn prop="category" :label="t('rd.samples_list.label_0d12cbd6562b')" width="80" align="center" />
                <CompatTableColumn prop="unit" :label="t('rd.samples_list.label_80b19d68b149')" width="70" align="center" />
                <CompatTableColumn v-if="canViewPrice" prop="taxIncludedUnitPrice" :label="t('rd.samples_list.label_ec8a013b96f5')" width="120" align="right">
                  <template #default="{ row }">{{ row.taxIncludedUnitPrice != null ? row.taxIncludedUnitPrice : '—' }}</template>
                </CompatTableColumn>
                <CompatTableColumn prop="storageType" :label="t('rd.samples_list.label_305687a2449e')" width="80" align="center">
                  <template #default="{ row }">{{ row.storageType || '—' }}</template>
                </CompatTableColumn>
              </CompatTable>
              <div style="font-size:12px;color:#909399;margin-top:6px">{{ t('rd.samples_list.text_76e547a8fa54') }} {{ r14Results.length }} {{ t('rd.samples_list.text_dfd7ca3f06c0') }}</div>
            </div>
            <CompatEmpty v-else-if="!r14Loading && r14Results.length === 0 && (r14MinPrice != null || r14MaxPrice != null)" :description="t('rd.samples_list.description_ca6c9675595b')" :image-size="48" style="padding:12px 0" />
          </UCard>
        </div>
      </el-collapse-transition>

      <!-- 研发需求列表 -->
      <CompatTable v-if="activeTab === 'requests'" :data="tableData" border stripe>
        <template #empty><ListEmptyExplain :empty-title="t('rd.samples.noDevelopmentRequestsYet')" :empty-hint="t('rd.samples.whenACustomerRequestsANew')" /></template>
        <CompatTableColumn prop="requestNumber" :label="t('rd.samples_list.label_8fd88b852542')" width="180" />
        <CompatTableColumn prop="customerName" :label="t('rd.samples_list.label_ad4af312dbc2')" min-width="130" />
        <CompatTableColumn prop="requirements" :label="t('rd.samples_list.label_700e2b8e48da')" min-width="200" show-overflow-tooltip />
        <CompatTableColumn prop="urgency" :label="t('rd.samples_list.label_0efa477b24b1')" width="80" align="center">
          <template #default="{ row }">
            <CompatTag :type="row.urgency === 'HIGH' ? 'danger' : row.urgency === 'LOW' ? 'info' : 'warning'" size="small">
              {{ ({ HIGH: t('rd.samples.urgent'), MEDIUM: t('rd.samples.normal'), LOW: t('rd.samples.low') } as Record<string, string>)[row.urgency] || row.urgency }}
            </CompatTag>
          </template>
        </CompatTableColumn>
        <CompatTableColumn prop="status" :label="t('rd.samples_list.label_6320b4a8722a')" width="100" align="center">
          <template #default="{ row }">
            <CompatTag :type="requestStatusMap[row.status]?.type || 'info'" size="small">{{ requestStatusMap[row.status]?.text || row.status }}</CompatTag>
          </template>
        </CompatTableColumn>
        <CompatTableColumn prop="submittedAt" :label="t('rd.samples_list.label_6bc352ca0ce0')" width="170" />
      </CompatTable>

      <!-- 样品列表 -->
      <CompatTable v-if="activeTab === 'samples'" :data="tableData" border stripe>
        <template #empty><ListEmptyExplain :empty-title="t('rd.samples.noSamplesYet')" :empty-hint="t('rd.samples.samplesAppearHereWhenARequest')" /></template>
        <CompatTableColumn prop="sampleCode" :label="t('rd.samples_list.label_83412a7aea0b')" width="180" />
        <CompatTableColumn prop="name" :label="t('rd.samples_list.label_7537a030f007')" min-width="130" />
        <CompatTableColumn prop="customerName" :label="t('rd.samples_list.label_27375b325d9d')" min-width="110" show-overflow-tooltip />
        <CompatTableColumn prop="specification" :label="t('rd.samples_list.label_9a5f70cfce43')" width="120" />
        <CompatTableColumn prop="productLevel" :label="t('rd.samples_list.label_09196b50b991')" width="90" align="center">
          <template #default="{ row }">{{ row.productLevel || '-' }}</template>
        </CompatTableColumn>
        <CompatTableColumn prop="salesperson" :label="t('rd.samples_list.label_5403222964c4')" width="90" />
        <CompatTableColumn prop="storageMethod" :label="t('rd.samples_list.label_735b1325bfb6')" width="90">
          <template #default="{ row }">{{ row.storageMethod || '-' }}</template>
        </CompatTableColumn>
        <CompatTableColumn prop="status" :label="t('rd.samples_list.label_2b200a85b94a')" width="110" align="center">
          <template #default="{ row }">
            <CompatTag :type="sampleStatusMap[row.status]?.type || 'info'" size="small">{{ sampleStatusMap[row.status]?.text || row.status }}</CompatTag>
          </template>
        </CompatTableColumn>
        <CompatTableColumn :label="t('rd.samples_list.label_ed31fbb483ee')" width="300" align="center">
          <template #default="{ row }">
            <UButton color="primary" variant="link" size="sm" @click="openTrackingDialog(row)">{{ t('rd.samples_list.action_6a94c58bfc90') }}</UButton>
            <template v-if="canWrite">
              <UButton v-if="['DRAFT','IN_PROGRESS','TESTING'].includes(row.status)" color="warning" variant="link" size="sm" @click="handleSampleAction(row.id, 'submit')">{{ t('rd.samples_list.action_034829aca81d') }}</UButton>
              <!-- SP10: 审核通过后由 SampleApprovedEvent 自动创建 BOM + 报价任务, 无需手动"提交报价申请" (旧按钮调用的 /request-quotation 端点不存在) -->
              <UBadge v-if="row.status === 'APPROVED'" color="success" size="sm" variant="outline" style="margin:0 4px">{{ t('rd.samples_list.text_f13fefa62f57') }}</UBadge>
              <UButton v-if="row.status === 'SUBMITTED'" color="success" variant="link" size="sm" @click="handleSampleAction(row.id, 'approve')">{{ t('rd.samples_list.action_1e9f2561b7cf') }}</UButton>
              <UButton v-if="row.status === 'SUBMITTED'" color="error" variant="link" size="sm" @click="handleSampleAction(row.id, 'reject')">{{ t('rd.samples_list.action_089e6ed3f55f') }}</UButton>
            </template>
          </template>
        </CompatTableColumn>
      </CompatTable>

      <!-- 报价任务列表 -->
      <CompatTable v-if="activeTab === 'quotations'" :data="tableData" border stripe>
        <template #empty><ListEmptyExplain :empty-title="t('rd.samples.noSampleQuotesYet')" :empty-hint="t('rd.samples.customerQuotesAppearHereOnceSamples')" /></template>
        <CompatTableColumn prop="taskNumber" :label="t('rd.samples_list.label_160691af2acc')" width="180" />
        <CompatTableColumn v-if="canViewPrice" prop="totalCost" :label="t('rd.samples_list.label_62a99c3d0282')" width="120" align="right">
          <template #default="{ row }">{{ row.totalCost || '-' }}</template>
        </CompatTableColumn>
        <CompatTableColumn v-if="canViewPrice" prop="suggestedPrice" :label="t('rd.samples_list.label_f51c365f0b1c')" width="120" align="right">
          <template #default="{ row }">{{ row.suggestedPrice || '-' }}</template>
        </CompatTableColumn>
        <CompatTableColumn v-if="canViewPrice" prop="finalPrice" :label="t('rd.samples_list.label_e7f972865b23')" width="120" align="right">
          <template #default="{ row }">{{ row.finalPrice || '-' }}</template>
        </CompatTableColumn>
        <CompatTableColumn v-if="canViewPrice" prop="profitMargin" :label="t('rd.samples_list.label_7ab0b643f4a5')" width="90" align="center">
          <template #default="{ row }">{{ row.profitMargin != null ? `${row.profitMargin}%` : '-' }}</template>
        </CompatTableColumn>
        <CompatTableColumn prop="status" :label="t('rd.samples_list.label_6320b4a8722a')" width="100" align="center">
          <template #default="{ row }">
            <CompatTag :type="(({ PENDING: 'warning', IN_PROGRESS: '', QUOTED: 'success', CONFIRMED: 'success' } as Record<string, string>)[row.status] || 'info')" size="small">
              {{ ({ PENDING: t('rd.samples.awaitingQuote'), IN_PROGRESS: t('rd.samples.quoting'), QUOTED: t('rd.samples.quoted'), CONFIRMED: t('rd.samples.confirmed') } as Record<string, string>)[row.status] || row.status }}
            </CompatTag>
          </template>
        </CompatTableColumn>
        <CompatTableColumn :label="t('rd.samples_list.label_ed31fbb483ee')" width="160" fixed="right">
          <template #default="{ row }">
            <UButton color="primary" variant="link" size="sm" @click="router.push(`/rd/quotations/${row.id}`)">{{ t('rd.samples_list.action_a748cc074f78') }}</UButton>
            <UButton color="info" variant="link" size="sm" @click="router.push(`/rd/quotations/${row.id}/three-price`)">{{ t('rd.samples_list.action_29b169eca644') }}</UButton>
          </template>
        </CompatTableColumn>
      </CompatTable>

      <CompatPagination
        v-if="pagination.total > pagination.size"
        style="margin-top:16px;justify-content:flex-end"
        :current-page="pagination.page + 1" :page-size="pagination.size" :total="pagination.total"
        layout="total, prev, pager, next"
        @current-change="(p: number) => { pagination.page = p - 1; loadData(); }"
      />
    </UCard>

    <!-- 新建研发需求 -->
    <CompatDialog v-model="requestDialogVisible" :title="t('rd.samples_list.title_cbe79e01aee3')" width="520px" destroy-on-close>
      <CompatForm label-width="90px">
        <CompatFormItem :label="t('rd.samples_list.label_27375b325d9d')" required><UInput v-model="requestForm.customerName" /></CompatFormItem>
        <CompatFormItem :label="t('rd.samples_list.label_323a881ebd47')"><UInput v-model="requestForm.customerContact" /></CompatFormItem>
        <CompatFormItem :label="t('rd.samples_list.label_077a801ceb9c')">
          <CompatSelect v-model="requestForm.urgency" style="width:100%">
            <CompatOption :label="t('rd.samples_list.label_0efa477b24b1')" value="HIGH" /><CompatOption :label="t('rd.samples_list.label_de907d10df98')" value="MEDIUM" /><CompatOption :label="t('rd.samples_list.label_aa9e366f68d3')" value="LOW" />
          </CompatSelect>
        </CompatFormItem>
        <CompatFormItem :label="t('rd.samples_list.label_700e2b8e48da')" required><CompatInput v-model="requestForm.requirements" type="textarea" :rows="4" /></CompatFormItem>
      </CompatForm>
      <template #footer>
        <UButton color="neutral" variant="outline" @click="requestDialogVisible = false">{{ t('rd.samples_list.action_2cd0f3be8738') }}</UButton>
        <UButton color="primary" :loading="submitting" @click="handleCreateRequest">{{ t('rd.samples_list.action_08a85f4ab4ba') }}</UButton>
      </template>
    </CompatDialog>

    <!-- 新建样品 -->
    <CompatDialog v-model="sampleDialogVisible" :title="t('rd.samples_list.title_a5af5dc0545d')" width="600px" destroy-on-close>
      <CompatForm label-width="90px">
        <CompatFormItem :label="t('rd.samples_list.label_27375b325d9d')"><UInput v-model="sampleForm.customerName" :placeholder="t('rd.samples_list.placeholder_27375b325d9d')" /></CompatFormItem>
        <CompatFormItem :label="t('rd.samples_list.label_5403222964c4')">
          <CompatSelect v-model="sampleForm.salesperson" :placeholder="t('rd.samples_list.placeholder_fa4a273f73c2')" filterable allow-create clearable style="width: 100%">
            <CompatOption v-for="u in salespersonList" :key="u.id" :label="u.fullName || u.username" :value="u.fullName || u.username" />
          </CompatSelect>
        </CompatFormItem>
        <CompatFormItem :label="t('rd.samples_list.label_7537a030f007')" required><UInput v-model="sampleForm.name" /></CompatFormItem>
        <CompatFormItem :label="t('rd.samples_list.label_9a5f70cfce43')"><UInput v-model="sampleForm.specification" :placeholder="t('rd.samples_list.placeholder_0aff8fe761bd')" /></CompatFormItem>
        <CompatFormItem :label="t('rd.samples_list.label_09196b50b991')">
          <CompatSelect v-model="sampleForm.productLevel" :placeholder="t('rd.samples_list.placeholder_7922a1ba6cf3')" clearable style="width: 100%">
            <CompatOption label="A" value="A" />
            <CompatOption label="B" value="B" />
            <CompatOption label="C" value="C" />
            <CompatOption label="D" value="D" />
          </CompatSelect>
        </CompatFormItem>
        <CompatFormItem :label="t('rd.samples_list.label_735b1325bfb6')">
          <CompatSelect v-model="sampleForm.storageMethod" :placeholder="t('rd.samples_list.placeholder_9f385c0c9b95')" clearable style="width: 100%">
            <CompatOption :label="t('rd.samples_list.label_3d79ec370a92')" value="冷冻" />
            <CompatOption :label="t('rd.samples_list.label_94cb8480bd78')" value="冷藏" />
            <CompatOption :label="t('rd.samples_list.label_9f66215f4022')" value="常温" />
          </CompatSelect>
        </CompatFormItem>
        <!-- Rule 3: 关联需求改 el-select (UUID → 研发需求编号+客户名) -->
        <CompatFormItem :label="t('rd.samples_list.label_6e12b9cd15ec')">
          <CompatSelect
            v-model="sampleForm.rdRequestId"
            filterable
            clearable
            :loading="rdRequestOptionsLoading"
            :placeholder="t('rd.samples_list.placeholder_6ec1c6e2d3ff')"
            style="width: 100%"
            @focus="loadRdRequestOptions"
          >
            <CompatOption
              v-for="r in rdRequestOptions"
              :key="r.id"
              :label="r.label"
              :value="r.id"
            />
          </CompatSelect>
        </CompatFormItem>
      </CompatForm>
      <template #footer>
        <UButton color="neutral" variant="outline" @click="sampleDialogVisible = false">{{ t('rd.samples_list.action_2cd0f3be8738') }}</UButton>
        <UButton color="primary" :loading="submitting" @click="handleCreateSample">{{ t('rd.samples_list.action_cde2cd071d25') }}</UButton>
      </template>
    </CompatDialog>

    <!-- 追踪记录 -->
    <CompatDialog v-model="trackingDialogVisible" :title="t('rd.samples_list.title_6a94c58bfc90')" width="700px" destroy-on-close>
      <CompatTable v-if="trackingRecords.length > 0" :data="trackingRecords" border size="small" style="margin-bottom: 16px">
        <CompatTableColumn prop="date" :label="t('rd.samples_list.label_70d0c1b33626')" width="120" />
        <CompatTableColumn prop="content" :label="t('rd.samples_list.label_330ca4e9382e')" min-width="200" show-overflow-tooltip />
        <CompatTableColumn prop="attachment" :label="t('rd.samples_list.label_c7225dbf105e')" width="100">
          <template #default="{ row }">
            <a v-if="row.attachment" :href="row.attachment" target="_blank" style="color: var(--el-color-primary)">{{ t('rd.samples_list.text_db8db0530432') }}</a>
            <span v-else>-</span>
          </template>
        </CompatTableColumn>
        <CompatTableColumn prop="recorder" :label="t('rd.samples_list.label_e6105bf7567b')" width="100" />
      </CompatTable>
      <CompatEmpty v-else :description="t('rd.samples_list.description_45e2b810f5f2')" :image-size="60" />

      <USeparator>{{ t('rd.samples_list.text_e5bb02117105') }}</USeparator>
      <CompatForm label-width="80px">
        <CompatFormItem :label="t('rd.samples_list.label_70d0c1b33626')">
          <CompatDatePicker v-model="newTracking.date" type="date" value-format="YYYY-MM-DD" style="width: 100%" disabled />
        </CompatFormItem>
        <CompatFormItem :label="t('rd.samples_list.label_330ca4e9382e')" required>
          <CompatInput v-model="newTracking.content" type="textarea" :rows="3" :placeholder="t('rd.samples_list.placeholder_e841274d912b')" />
        </CompatFormItem>
        <CompatFormItem :label="t('rd.samples_list.label_c7225dbf105e')">
          <UInput v-model="newTracking.attachment" :placeholder="t('rd.samples_list.placeholder_91b3987f11a4')" />
        </CompatFormItem>
        <CompatFormItem :label="t('rd.samples_list.label_e6105bf7567b')">
          <UInput v-model="newTracking.recorder" disabled />
        </CompatFormItem>
      </CompatForm>
      <template #footer>
        <UButton color="neutral" variant="outline" @click="trackingDialogVisible = false">{{ t('rd.samples_list.action_3fd47edce45b') }}</UButton>
        <UButton color="primary" :loading="submitting" @click="addTrackingRecord" :disabled="!newTracking.content">{{ t('rd.samples_list.action_42845d86b969') }}</UButton>
      </template>
    </CompatDialog>
  </div>
</template>
