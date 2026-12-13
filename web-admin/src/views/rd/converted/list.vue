<script setup lang="ts">
import { CompatButton, CompatInput, CompatPagination, CompatTable, CompatTableColumn } from '@/components/compat';
import { useCompatMessages } from '@/components/compat/messages';
const { ElMessage } = useCompatMessages();
import { useT } from '@/i18n-pilot/useT';
const { t } = useT();

import ListEmptyExplain from '@/components/common/ListEmptyExplain.vue';
import { ref, computed, onMounted } from 'vue';
import { useAuthStore } from '@/store/modules/auth';
import { get } from '@/api/request';

import { Search, Refresh } from '@element-plus/icons-vue';
import type { TableRow } from '@/types/api';

// V3 P1-3 / v1 §2.1 — "已转样品库" 专用视图
// 客户要求 (1007s): "只保留 2 个页面: 研发样品管理 + 转样品库"
// 本页显示 productStatus='已转报模' 的样品, 作为成品转化后的"样品库".

const authStore = useAuthStore();
const factoryId = computed(() => authStore.factoryId);

const loading = ref(false);
const tableData = ref<TableRow[]>([]);
const pagination = ref({ page: 1, size: 20, total: 0 });
const searchForm = ref({ customerName: '', name: '' });

async function loadData() {
  if (!factoryId.value) return;
  loading.value = true;
  try {
    const params: TableRow = {
      page: pagination.value.page,
      size: pagination.value.size,
      productStatus: '已转报模',
    };
    if (searchForm.value.name) params.name = searchForm.value.name;
    if (searchForm.value.customerName) params.customerName = searchForm.value.customerName;
    const res = await get(`/${factoryId.value}/rd/samples`, { params });
    if (res.success) {
      let items = res.data.content || [];
      // 后端不一定支持 productStatus 参数, 前端兜底过滤
      items = items.filter((r: TableRow) =>
        String(r.productStatus || '') === '已转报模'
      );
      if (searchForm.value.name) {
        const kw = searchForm.value.name.toLowerCase();
        items = items.filter((r: TableRow) =>
          String(r.name || '').toLowerCase().includes(kw)
        );
      }
      if (searchForm.value.customerName) {
        const kw = searchForm.value.customerName.toLowerCase();
        items = items.filter((r: TableRow) =>
          String(r.customerName || '').toLowerCase().includes(kw)
        );
      }
      tableData.value = items;
      pagination.value.total = items.length;
    }
  } catch (e) {
    // Interceptor shows specific toast; dedupe fallback
    console.error('[失败]', e);
  } finally {
    loading.value = false;
  }
}

function handleSearch() {
  pagination.value.page = 0;
  loadData();
}

function resetSearch() {
  searchForm.value = { customerName: '', name: '' };
  pagination.value.page = 0;
  loadData();
}

function handlePageChange(page: number) {
  pagination.value.page = page - 1;
  loadData();
}

onMounted(() => loadData());
</script>

<template>
  <div class="page-wrapper" v-loading="loading">
    <UCard >
      <template #header>
        <div style="display:flex;justify-content:space-between;align-items:center">
          <span style="font-size:16px;font-weight:600">{{ t('rd.converted_list.text_fecc7ec2c29d') }}</span>
          <UBadge variant="soft" color="success" size="sm">{{ pagination.total }} {{ t('rd.converted_list.text_ee2d11da9d73') }}</UBadge>
        </div>
      </template>

      <div style="display:flex;gap:8px;margin-bottom:16px;flex-wrap:wrap">
        <CompatInput
          v-model="searchForm.name"
          :placeholder="t('rd.converted_list.placeholder_4198a6b3c066')"
          clearable
          style="width:180px"
          :prefix-icon="Search"
          @keyup.enter="handleSearch"
        />
        <CompatInput
          v-model="searchForm.customerName"
          :placeholder="t('rd.converted_list.placeholder_2cbab13565d8')"
          clearable
          style="width:160px"
          @keyup.enter="handleSearch"
        />
        <CompatButton type="primary" :icon="Search" @click="handleSearch">{{ t('rd.converted_list.action_44ce7ae909bb') }}</CompatButton>
        <CompatButton :icon="Refresh" @click="resetSearch">{{ t('rd.converted_list.action_cb5d682bac3d') }}</CompatButton>
      </div>

      <CompatTable :data="tableData" border stripe>
        <template #empty><ListEmptyExplain :empty-title="t('rd.converted.noTransfersToTheSampleLibrary')" :empty-hint="t('rd.converted.approvedSamplesAppearHereOnceTransferred')" /></template>
        <CompatTableColumn prop="sampleCode" :label="t('rd.converted_list.label_83412a7aea0b')" width="180" />
        <CompatTableColumn prop="name" :label="t('rd.converted_list.label_4198a6b3c066')" min-width="140" />
        <CompatTableColumn prop="customerName" :label="t('rd.converted_list.label_27375b325d9d')" min-width="120" show-overflow-tooltip />
        <CompatTableColumn prop="specification" :label="t('rd.converted_list.label_381879e1e191')" width="120" show-overflow-tooltip />
        <CompatTableColumn prop="productLevel" :label="t('rd.converted_list.label_3d9d02e83d39')" width="80" align="center">
          <template #default="{ row }">{{ row.productLevel || '-' }}</template>
        </CompatTableColumn>
        <CompatTableColumn prop="salesperson" :label="t('rd.converted_list.label_5403222964c4')" width="100" />
        <CompatTableColumn prop="sellingPoints" :label="t('rd.converted_list.label_89e37145f8dc')" min-width="140" show-overflow-tooltip>
          <template #default="{ row }">{{ row.sellingPoints || '-' }}</template>
        </CompatTableColumn>
        <CompatTableColumn prop="customerExpectedPrice" :label="t('rd.converted_list.label_f3adf688e5f1')" width="110" align="right">
          <template #default="{ row }">
            {{ row.customerExpectedPrice ? '¥' + Number(row.customerExpectedPrice).toFixed(2) : '-' }}
          </template>
        </CompatTableColumn>
        <CompatTableColumn prop="updatedAt" :label="t('rd.converted_list.label_4cdf6bd71291')" width="170" />
      </CompatTable>

      <div style="display:flex;justify-content:flex-end;margin-top:16px">
        <CompatPagination
          v-model:current-page="pagination.page"
          v-model:page-size="pagination.size"
          :total="pagination.total"
          :page-sizes="[10, 20, 50]"
          layout="total, sizes, prev, pager, next"
          @current-change="handlePageChange"
          @size-change="loadData"
        />
      </div>
    </UCard>
  </div>
</template>
