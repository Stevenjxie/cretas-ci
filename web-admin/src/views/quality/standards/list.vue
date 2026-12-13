<script setup lang="ts">
import { CompatButton, CompatCheckbox, CompatDialog, CompatForm, CompatFormItem, CompatIcon, CompatInput, CompatInputNumber, CompatOption, CompatPagination, CompatSelect, CompatTable, CompatTableColumn, CompatTag } from '@/components/compat';
import { useCompatMessages } from '@/components/compat/messages';
const { ElMessage, ElMessageBox } = useCompatMessages();

import { ref, computed, onMounted } from 'vue';
import { useAuthStore } from '@/store/modules/auth';
import { usePermissionStore } from '@/store/modules/permission';
import { get, post, put, del } from '@/api/request';
import { useT } from '@/i18n-pilot/useT';

import { Plus, Search, Refresh, Check, Close } from '@element-plus/icons-vue';
import type { TableRow } from '@/types/api';

const authStore = useAuthStore();
const permissionStore = usePermissionStore();
const factoryId = computed(() => authStore.factoryId);
const canWrite = computed(() => permissionStore.canWrite('quality'));
const { t } = useT();

const loading = ref(false);
const tableData = ref<TableRow[]>([]);
const pagination = ref({ page: 1, size: 20, total: 0 });
const searchForm = ref({
  category: '',
  keyword: ''
});

// 统计数据 —— 字段名必须与后端 QualityCheckItemServiceImpl.getStatistics() 逐字一致,
// 有闸钉着 (statisticsFieldNamesMatchBackend.source.spec.ts)。
// ⛔ 初始值用 null 不用 0: 加载完成前显示「—」, 而不是一个看起来很真的 0。
//    这四个字段 2026-08-28 之前分别叫 totalItems/enabledItems/requiredItems/criticalItems,
//    与后端【一个都对不上】, 而 `|| 0` 把这件事伪装成了「真值就是 0」。
const statistics = ref<{
  totalCount: number | null;
  enabledCount: number | null;
  requiredCount: number | null;
  criticalCount: number | null;
}>({
  totalCount: null,
  enabledCount: null,
  requiredCount: null,
  criticalCount: null
});
const categoryStats = ref<Record<string, number>>({});
const productTypes = ref<Array<{ id: string; name?: string }>>([]);
const bindingVisible = ref(false);
const bindingLoading = ref(false);
const bindingItem = ref<TableRow | null>(null);
const bindingForm = ref({ productTypeId: '', overrideMinValue: null as number | null, overrideMaxValue: null as number | null, overrideStandardValue: '', overrideIsRequired: null as boolean | null });

// 新建/编辑对话框
const dialogVisible = ref(false);
const dialogLoading = ref(false);
const editingId = ref<string | null>(null);
const itemForm = ref({
  itemName: '',
  category: '',
  description: '',
  checkMethod: '',
  standardReference: '',
  valueType: 'RANGE',
  standardValue: '',
  minValue: null as number | null,
  maxValue: null as number | null,
  unit: '',
  severity: 'MINOR',
  isRequired: false,
  enabled: true
});

const categories = computed(() => [
  { value: 'SENSORY', label: t('quality.standards.sensory') },
  { value: 'PHYSICAL', label: t('quality.standards.physical') },
  { value: 'CHEMICAL', label: t('quality.standards.chemical') },
  { value: 'MICROBIOLOGICAL', label: t('quality.standards.microbiological') },
  { value: 'PACKAGING', label: t('quality.standards.packaging') }
]);

const severities = computed(() => [
  { value: 'CRITICAL', label: t('quality.standards.critical') },
  { value: 'MAJOR', label: t('quality.standards.major') },
  { value: 'MINOR', label: t('quality.standards.minor') }
]);

const valueTypes = computed(() => [
  { value: 'RANGE', label: t('quality.standards.range') },
  { value: 'NUMERIC', label: t('quality.standards.number') },
  { value: 'TEXT', label: t('quality.standards.text') },
  { value: 'BOOLEAN', label: t('quality.standards.yesNo') },
]);

onMounted(() => {
  loadData();
  loadStatistics();
  loadProductTypes();
});

async function loadProductTypes() {
  if (!factoryId.value) return;
  try {
    const response = await get(`/${factoryId.value}/product-types`, { params: { page: 1, size: 200 } });
    const data = response.data as { content?: Array<Record<string, unknown>> } | Array<Record<string, unknown>>;
    const rows = Array.isArray(data) ? data : (data?.content || []);
    productTypes.value = rows.map((row) => ({ id: String(row.id || ''), name: String(row.name || row.productName || '') }));
  } catch (error) { console.error('加载产品失败:', error); }
}

function openBinding(row: TableRow) {
  bindingItem.value = row;
  bindingForm.value = { productTypeId: '', overrideMinValue: null, overrideMaxValue: null, overrideStandardValue: '', overrideIsRequired: null };
  bindingVisible.value = true;
}

async function submitBinding() {
  if (!factoryId.value || !bindingItem.value?.id || !bindingForm.value.productTypeId) return;
  bindingLoading.value = true;
  try {
    const response = await post(`/${factoryId.value}/quality-check-items/bindings`, { qualityCheckItemId: bindingItem.value.id, ...bindingForm.value, enabled: true });
    if (!response.success) throw new Error(response.message || t('quality.standards.linkFailed'));
    ElMessage.success(t('quality.standards.productStandardLinked')); bindingVisible.value = false; loadData();
  } catch (error) { ElMessage.error(error instanceof Error ? error.message : t('quality.standards.linkFailed')); }
  finally { bindingLoading.value = false; }
}

async function loadData() {
  if (!factoryId.value) return;

  loading.value = true;
  try {
    const params: Record<string, string | number> = {
      page: pagination.value.page,
      size: pagination.value.size
    };
    if (searchForm.value.keyword) params.keyword = searchForm.value.keyword;
    if (searchForm.value.category) params.category = searchForm.value.category;
    const response = await get(`/${factoryId.value}/quality-check-items`, { params });
    if (response.success && response.data) {
      tableData.value = response.data.content || [];
      pagination.value.total = response.data.totalElements || 0;
    } else if (response.success === false) {
      ElMessage.error(response.message || t('quality.standards.failedToLoadData'));
    }
  } catch (error) {
    // Interceptor already shows specific sticky toast for ApiError.
    console.error('加载失败:', error);
  } finally {
    loading.value = false;
  }
}

async function loadStatistics() {
  if (!factoryId.value) return;
  try {
    const [statsRes, catRes] = await Promise.allSettled([
      get(`/${factoryId.value}/quality-check-items/statistics`),
      get(`/${factoryId.value}/quality-check-items/statistics/by-category`)
    ]);

    if (statsRes.status === 'fulfilled' && statsRes.value.success) {
      statistics.value = statsRes.value.data || statistics.value;
    }
    if (catRes.status === 'fulfilled' && catRes.value.success) {
      categoryStats.value = catRes.value.data || {};
    }
  } catch (error) {
    // Interceptor already shows specific sticky toast for ApiError.
    console.error('加载统计失败:', error);
  }
}

function handleSearch() {
  pagination.value.page = 1;
  loadData();
}

function handleRefresh() {
  searchForm.value = { category: '', keyword: '' };
  pagination.value.page = 1;
  loadData();
  loadStatistics();
}

function handlePageChange(page: number) {
  pagination.value.page = page;
  loadData();
}

function handleSizeChange(size: number) {
  pagination.value.size = size;
  pagination.value.page = 1;
  loadData();
}

function handleCreate() {
  editingId.value = null;
  itemForm.value = {
    itemName: '',
    category: '',
    description: '',
    checkMethod: '',
    standardReference: '',
    valueType: 'RANGE',
    standardValue: '',
    minValue: null,
    maxValue: null,
    unit: '',
    severity: 'MINOR',
    isRequired: false,
    enabled: true
  };
  dialogVisible.value = true;
}

function handleEdit(row: TableRow) {
  editingId.value = row.id;
  itemForm.value = {
    itemName: row.itemName || '',
    category: row.category || '',
    description: row.description || '',
    checkMethod: row.checkMethod || '',
    standardReference: row.standardReference || '',
    valueType: row.valueType || 'RANGE',
    standardValue: row.standardValue || '',
    minValue: row.minValue,
    maxValue: row.maxValue,
    unit: row.unit || '',
    severity: row.severity || 'MINOR',
    isRequired: row.isRequired || false,
    enabled: row.enabled !== false
  };
  dialogVisible.value = true;
}

async function submitForm() {
  if (!itemForm.value.itemName || !itemForm.value.category) {
    ElMessage.warning(t('quality.standards.enterANameAndCategory'));
    return;
  }

  dialogLoading.value = true;
  try {
    const payload = { ...itemForm.value };
    if (payload.valueType !== 'RANGE' && payload.valueType !== 'NUMERIC') {
      payload.minValue = null;
      payload.maxValue = null;
      payload.unit = '';
    }
    let response;
    if (editingId.value) {
      response = await put(`/${factoryId.value}/quality-check-items/${editingId.value}`, payload);
    } else {
      response = await post(`/${factoryId.value}/quality-check-items`, payload);
    }
    if (response.success) {
      ElMessage.success(editingId.value ? t('quality.standards.updated') : t('quality.standards.created'));
      dialogVisible.value = false;
      loadData();
      loadStatistics();
    } else {
      ElMessage.error(response.message || t('quality.standards.operationFailed'));
    }
  } catch (error) {
    // Interceptor already shows specific sticky toast; debug-only log.
    console.error('[提交失败]', error);
  } finally {
    dialogLoading.value = false;
  }
}

async function handleDelete(row: TableRow) {
  try {
    await ElMessageBox.confirm(t('quality.standards.deleteInspectionItem', { v0: row.itemName }), t('quality.standards.confirmDeletion'), { type: 'warning' });
  } catch { return; }

  try {
    const response = await del(`/${factoryId.value}/quality-check-items/${row.id}`);
    if (response.success) {
      ElMessage.success(t('quality.standards.deleted'));
      loadData();
      loadStatistics();
    } else {
      ElMessage.error(response.message || t('quality.standards.deletionFailed'));
    }
  } catch (e) {
    // Interceptor shows specific toast; dedupe fallback
    console.error('[失败]', e);
  }
}

async function handleToggleEnabled(row: TableRow) {
  const newEnabled = !row.enabled;
  const action = newEnabled ? 'enable' : 'disable';
  try {
    const response = await post(`/${factoryId.value}/quality-check-items/batch/${action}`, [row.id]);
    if (response.success) {
      row.enabled = newEnabled;
      ElMessage.success(newEnabled ? t('quality.standards.enabled') : t('quality.standards.disabled'));
      loadStatistics();
    } else {
      ElMessage.error(response.message || t('quality.standards.operationFailed'));
    }
  } catch (e) {
    // Interceptor shows specific toast; dedupe fallback
    console.error('[失败]', e);
  }
}

function getCategoryText(category: string) {
  const map: Record<string, string> = {
    SENSORY: t('quality.standards.sensory'),
    PHYSICAL: t('quality.standards.physical'),
    CHEMICAL: t('quality.standards.chemical'),
    MICROBIOLOGICAL: t('quality.standards.microbiological'),
    PACKAGING: t('quality.standards.packaging')
  };
  return map[category] || category;
}

function getCategoryType(category: string) {
  const map: Record<string, string> = {
    SENSORY: '',
    PHYSICAL: 'success',
    CHEMICAL: 'warning',
    MICROBIOLOGICAL: 'danger',
    PACKAGING: 'info'
  };
  return map[category] || 'info';
}

function getSeverityType(severity: string) {
  const map: Record<string, string> = {
    CRITICAL: 'danger',
    MAJOR: 'warning',
    MINOR: 'info'
  };
  return map[severity] || 'info';
}

function getSeverityText(severity: string) {
  const map: Record<string, string> = {
    CRITICAL: t('quality.standards.critical'),
    MAJOR: t('quality.standards.major'),
    MINOR: t('quality.standards.minor')
  };
  return map[severity] || severity || '-';
}

function formatStandard(row: TableRow) {
  if (row.minValue !== null && row.maxValue !== null) {
    return `${row.minValue} - ${row.maxValue} ${row.unit || ''}`;
  }
  if (row.standardValue) {
    return `${row.standardValue} ${row.unit || ''}`;
  }
  return '-';
}

// 过滤显示的数据 (前端过滤 keyword 和 category)
const filteredData = computed(() => {
  let data = tableData.value;
  if (searchForm.value.category) {
    data = data.filter(item => item.category === searchForm.value.category);
  }
  if (searchForm.value.keyword) {
    const kw = searchForm.value.keyword.toLowerCase();
    data = data.filter(item =>
      (item.itemName || '').toLowerCase().includes(kw) ||
      (item.itemCode || '').toLowerCase().includes(kw) ||
      (item.description || '').toLowerCase().includes(kw)
    );
  }
  return data;
});
</script>

<template>
  <div class="page-wrapper">
    <!-- 统计卡片 -->
    <div class="statistics-row">
      <!-- 🔴 2026-08-28 视觉验收抓到: 这四个字段名【没有一个】与后端对得上。
           前端读 totalItems / enabledItems / requiredItems / criticalItems,
           后端产出 total / requiredCount / criticalCount（且没有「已启用」这个概念）
           ⇒ 四张卡全是 undefined, 经 `|| 0` 兜底一律显示 0。
           生产实测(F006): 质检项 1 条且 enabled=true, 而「已启用」卡显示 0。
           之所以没人发现: 三个真值恰好是 0, 第一张有 `|| tableData.length` 回退。
           ⛔ 那个回退还是错的 —— tableData 是【当前页】, 超过一页就少报总数。 -->
      <UCard class="stat-card" >
        <div class="stat-content">
          <div class="stat-value">{{ statistics.totalCount ?? '—' }}</div>
          <div class="stat-label">{{ t('quality.standards.totalInspectionItems') }}</div>
        </div>
      </UCard>
      <UCard class="stat-card success" >
        <div class="stat-content">
          <div class="stat-value">{{ statistics.enabledCount ?? '—' }}</div>
          <div class="stat-label">{{ t('quality.standards.enabled') }}</div>
        </div>
      </UCard>
      <UCard class="stat-card warning" >
        <div class="stat-content">
          <div class="stat-value">{{ statistics.requiredCount ?? '—' }}</div>
          <div class="stat-label">{{ t('quality.standards.requiredChecks') }}</div>
        </div>
      </UCard>
      <UCard class="stat-card danger" >
        <div class="stat-content">
          <div class="stat-value">{{ statistics.criticalCount ?? '—' }}</div>
          <div class="stat-label">{{ t('quality.standards.criticalItems') }}</div>
        </div>
      </UCard>
    </div>

    <UCard class="page-card" >
      <template #header>
        <div class="card-header">
          <div class="header-left">
            <span class="page-title">{{ t('quality.standards.inspectionStandards') }}</span>
            <span class="data-count">{{ t('quality.standards.records', { v0: pagination.total }) }}</span>
          </div>
          <div class="header-right">
            <CompatButton v-if="canWrite" type="primary" :icon="Plus" @click="handleCreate">
              {{ t('quality.standards.newStandard') }}
            </CompatButton>
          </div>
        </div>
      </template>

      <div class="search-bar">
        <CompatInput
          v-model="searchForm.keyword"
          :placeholder="t('quality.standards.searchByNameOrCode')"
          :prefix-icon="Search"
          clearable
          style="width: 220px"
          @keyup.enter="handleSearch"
        />
        <CompatSelect v-model="searchForm.category" :placeholder="t('quality.standards.allCategories')" clearable style="width: 150px">
          <CompatOption
            v-for="cat in categories"
            :key="cat.value"
            :label="cat.label"
            :value="cat.value"
          />
        </CompatSelect>
        <CompatButton type="primary" :icon="Search" @click="handleSearch">{{ t('quality.standards.search') }}</CompatButton>
        <CompatButton :icon="Refresh" @click="handleRefresh">{{ t('quality.standards.reset') }}</CompatButton>
      </div>

      <CompatTable :data="filteredData" v-loading="loading" :empty-text="t('quality.standards.noData')" stripe border style="width: 100%">
        <CompatTableColumn prop="itemCode" :label="t('quality.standards.code')" width="120" />
        <CompatTableColumn prop="itemName" :label="t('quality.standards.inspectionItem')" min-width="150" show-overflow-tooltip />
        <CompatTableColumn :label="t('quality.inspectionStage.version')" width="110">
          <template #default="{ row }">{{ row.version != null ? `v${row.version}` : '—' }}</template>
        </CompatTableColumn>
        <CompatTableColumn prop="category" :label="t('quality.standards.category')" width="120" align="center">
          <template #default="{ row }">
            <CompatTag :type="getCategoryType(row.category)" size="small">
              {{ getCategoryText(row.category) }}
            </CompatTag>
          </template>
        </CompatTableColumn>
        <CompatTableColumn :label="t('quality.standards.standardValue')" width="160">
          <template #default="{ row }">
            {{ formatStandard(row) }}
          </template>
        </CompatTableColumn>
        <CompatTableColumn prop="checkMethod" :label="t('quality.standards.testMethod')" min-width="120" show-overflow-tooltip />
        <CompatTableColumn prop="severity" :label="t('quality.standards.severity')" width="100" align="center">
          <template #default="{ row }">
            <CompatTag :type="getSeverityType(row.severity)" size="small">
              {{ getSeverityText(row.severity) }}
            </CompatTag>
          </template>
        </CompatTableColumn>
        <CompatTableColumn prop="isRequired" :label="t('quality.standards.required')" width="70" align="center">
          <template #default="{ row }">
            <CompatIcon v-if="row.isRequired" color="#67C23A"><Check /></CompatIcon>
            <span v-else>-</span>
          </template>
        </CompatTableColumn>
        <CompatTableColumn prop="enabled" :label="t('quality.firstArticle.status')" width="80" align="center">
          <template #default="{ row }">
            <CompatTag :type="row.enabled ? 'success' : 'info'" size="small">
              {{ row.enabled ? t('quality.standards.enable') : t('quality.standards.disable') }}
            </CompatTag>
          </template>
        </CompatTableColumn>
        <CompatTableColumn prop="bindingCount" :label="t('quality.standards.link')" width="70" align="center">
          <template #default="{ row }">
            {{ row.bindingCount || 0 }}
          </template>
        </CompatTableColumn>
        <CompatTableColumn :label="t('quality.firstArticle.actions')" width="200" fixed="right" align="center">
          <template #default="{ row }">
            <UButton color="primary" variant="link" size="sm" @click="handleEdit(row)">{{ t('quality.standards.edit') }}</UButton>
            <CompatButton
              v-if="canWrite"
              :type="row.enabled ? 'warning' : 'success'"
              link
              size="small"
              @click="handleToggleEnabled(row)"
            >{{ row.enabled ? t('quality.standards.disable') : t('quality.standards.enable') }}</CompatButton>
            <UButton
              v-if="canWrite"
              color="error"
              variant="link"
              size="sm"
              @click="handleDelete(row)"
            >{{ t('quality.standards.delete') }}</UButton>
            <UButton v-if="canWrite" color="primary" variant="link" size="sm" @click="openBinding(row)">{{ t('quality.standards.linkProduct') }}</UButton>
          </template>
        </CompatTableColumn>
      </CompatTable>

      <div class="pagination-wrapper">
        <CompatPagination
          v-model:current-page="pagination.page"
          v-model:page-size="pagination.size"
          :page-sizes="[10, 20, 50, 100]"
          :total="pagination.total"
          layout="total, sizes, prev, pager, next, jumper"
          @current-change="handlePageChange"
          @size-change="handleSizeChange"
        />
      </div>
    </UCard>

    <!-- 新建/编辑对话框 -->
    <CompatDialog v-model="dialogVisible" :title="editingId ? t('quality.standards.editInspectionStandard') : t('quality.standards.newInspectionStandard')" width="600px">
      <CompatForm :model="itemForm" label-width="100px">
        <CompatFormItem :label="t('quality.standards.testName')" required>
          <UInput v-model="itemForm.itemName" :placeholder="t('quality.standards.eGTotalPlateCount')" />
        </CompatFormItem>
        <CompatFormItem :label="t('quality.standards.testCategory')" required>
          <CompatSelect v-model="itemForm.category" :placeholder="t('quality.standards.selectACategory')" data-testid="quality-category" style="width: 100%">
            <CompatOption
              v-for="cat in categories"
              :key="cat.value"
              :label="cat.label"
              :value="cat.value"
            />
          </CompatSelect>
        </CompatFormItem>
        <CompatFormItem :label="t('quality.standards.testMethod')">
          <UInput v-model="itemForm.checkMethod" :placeholder="t('quality.standards.eGPlateCountMethod')" />
        </CompatFormItem>
        <CompatFormItem :label="t('quality.standards.referenceStandard')">
          <UInput v-model="itemForm.standardReference" :placeholder="t('quality.standards.eGGB478922022')" />
        </CompatFormItem>
        <CompatFormItem :label="t('quality.standards.valueType')" required>
          <CompatSelect v-model="itemForm.valueType" data-testid="quality-value-type" style="width: 100%">
            <CompatOption v-for="type in valueTypes" :key="type.value" :label="type.label" :value="type.value" />
          </CompatSelect>
        </CompatFormItem>
        <CompatFormItem :label="t('quality.standards.standardValue')">
          <CompatSelect v-if="itemForm.valueType === 'BOOLEAN'" v-model="itemForm.standardValue" data-testid="quality-boolean-value" style="width: 100%">
            <CompatOption :label="t('quality.standards.yes')" value="true" />
            <CompatOption :label="t('quality.standards.no')" value="false" />
          </CompatSelect>
          <UInput v-else v-model="itemForm.standardValue" :placeholder="t('quality.standards.eG10000CFUG')" />
        </CompatFormItem>
        <CompatFormItem v-if="itemForm.valueType === 'RANGE' || itemForm.valueType === 'NUMERIC'" :label="t('quality.standards.limits')">
          <div style="display: flex; gap: 8px; align-items: center;">
            <CompatInputNumber v-model="itemForm.minValue" :precision="2" :placeholder="t('quality.standards.minimum')" style="flex: 1" />
            <span>~</span>
            <CompatInputNumber v-model="itemForm.maxValue" :precision="2" :placeholder="t('quality.standards.maximum')" style="flex: 1" />
            <UInput v-model="itemForm.unit" :placeholder="t('quality.standards.unit')" style="width: 80px" />
          </div>
        </CompatFormItem>
        <CompatFormItem :label="t('quality.standards.severity')">
          <CompatSelect v-model="itemForm.severity" style="width: 100%">
            <CompatOption
              v-for="s in severities"
              :key="s.value"
              :label="s.label"
              :value="s.value"
            />
          </CompatSelect>
        </CompatFormItem>
        <CompatFormItem :label="t('quality.standards.description')">
          <CompatInput v-model="itemForm.description" type="textarea" :rows="2" />
        </CompatFormItem>
        <CompatFormItem :label="t('quality.standards.options')">
          <CompatCheckbox v-model="itemForm.isRequired">{{ t('quality.standards.requiredChecks') }}</CompatCheckbox>
          <CompatCheckbox v-model="itemForm.enabled">{{ t('quality.standards.enable') }}</CompatCheckbox>
        </CompatFormItem>
      </CompatForm>
      <template #footer>
        <UButton color="neutral" variant="outline" @click="dialogVisible = false">{{ t('quality.standards.cancel') }}</UButton>
        <UButton color="primary" :loading="dialogLoading" @click="submitForm">
          {{ editingId ? t('quality.standards.update') : t('quality.standards.createStandard') }}
        </UButton>
      </template>
    </CompatDialog>
    <CompatDialog v-model="bindingVisible" :title="t('quality.standards.linkProductInspectionStandard')" width="520px">
      <CompatForm label-width="120px">
        <CompatFormItem :label="t('quality.standards.qualityCheck')"><span>{{ bindingItem?.itemName }}</span></CompatFormItem>
        <CompatFormItem :label="t('quality.firstArticle.product')" required>
          <CompatSelect v-model="bindingForm.productTypeId" filterable style="width: 100%" :placeholder="t('quality.standards.selectAProduct')">
            <CompatOption v-for="product in productTypes" :key="product.id" :label="product.name || product.id" :value="product.id" />
          </CompatSelect>
        </CompatFormItem>
        <CompatFormItem :label="t('quality.standards.overrideMinimum')"><CompatInputNumber v-model="bindingForm.overrideMinValue" :precision="2" /></CompatFormItem>
        <CompatFormItem :label="t('quality.standards.overrideMaximum')"><CompatInputNumber v-model="bindingForm.overrideMaxValue" :precision="2" /></CompatFormItem>
        <CompatFormItem :label="t('quality.standards.overrideStandardValue')"><UInput v-model="bindingForm.overrideStandardValue" /></CompatFormItem>
        <CompatFormItem :label="t('quality.standards.overrideRequirement')"><CompatSelect v-model="bindingForm.overrideIsRequired" clearable><CompatOption :label="t('quality.standards.required')" :value="true" /><CompatOption :label="t('quality.standards.optional')" :value="false" /></CompatSelect></CompatFormItem>
      </CompatForm>
      <template #footer><UButton color="neutral" variant="outline" @click="bindingVisible = false">{{ t('quality.standards.cancel') }}</UButton><UButton color="primary" :loading="bindingLoading" @click="submitBinding">{{ t('quality.standards.link') }}</UButton></template>
    </CompatDialog>
  </div>
</template>

<style lang="scss" scoped>
.page-wrapper {
  height: 100%;
  width: 100%;
  display: flex;
  flex-direction: column;
  gap: 16px;
}

.statistics-row {
  display: grid;
  grid-template-columns: repeat(4, 1fr);
  gap: 16px;
}

.stat-card {
  .stat-content {
    text-align: center;
    padding: 8px 0;
  }

  .stat-value {
    font-size: 28px;
    font-weight: 600;
    color: var(--cs-primary);
  }

  .stat-label {
    font-size: 14px;
    color: #909399;
    margin-top: 8px;
  }

  &.success .stat-value { color: #67c23a; }
  &.warning .stat-value { color: #e6a23c; }
  &.danger .stat-value { color: #f56c6c; }
}

.page-card {
  flex: 1;
  display: flex;
  flex-direction: column;

  :deep(.el-card__header) {
    padding: 16px 20px;
    border-bottom: 1px solid var(--border-color-lighter, #ebeef5);
  }

  :deep(.el-card__body) {
    flex: 1;
    display: flex;
    flex-direction: column;
    padding: 20px;
  }
}

.card-header {
  display: flex;
  justify-content: space-between;
  align-items: center;

  .header-left {
    display: flex;
    align-items: baseline;
    gap: 12px;

    .page-title {
      font-size: 16px;
      font-weight: 600;
      color: var(--text-color-primary, #303133);
    }

    .data-count {
      font-size: 13px;
      color: var(--text-color-secondary, #909399);
    }
  }
}

.search-bar {
  display: flex;
  gap: 12px;
  margin-bottom: 16px;
  flex-wrap: wrap;
}

.el-table {
  flex: 1;
}

.pagination-wrapper {
  display: flex;
  justify-content: flex-end;
  padding-top: 16px;
  border-top: 1px solid var(--border-color-lighter, #ebeef5);
  margin-top: 16px;
}

@media (max-width: 768px) {
  .statistics-row {
    grid-template-columns: repeat(2, 1fr);
  }
}
</style>
