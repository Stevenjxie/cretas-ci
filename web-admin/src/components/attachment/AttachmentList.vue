<template>
  <div class="attachment-list">
    <el-skeleton v-if="loading" :rows="2" animated />
    <el-alert v-else-if="error" :title="error" type="error" :closable="false" />
    <el-empty v-else-if="list.length === 0" :description="emptyText ?? localize('common.attachmentlist.description_099b0fedd0eb')" :image-size="60" />
    <div v-else class="att-grid">
      <el-card
        v-for="att in list"
        :key="att.id"
        class="att-card"
        shadow="hover"
        body-style="padding: 8px"
      >
        <div class="att-row">
          <button type="button" class="att-thumb" :aria-label="att.fileName" @click="open(att)">
            <img v-if="thumbnails[att.id]" :src="thumbnails[att.id]" alt="" class="thumb-image"
              @error="delete thumbnails[att.id]" />
            <span v-else class="thumb-icon">{{ isPdf(att) ? 'PDF' : categoryIcon(att.fileCategory) }}</span>
          </button>
          <div class="att-meta">
            <div class="att-name" :title="att.fileName">{{ att.fileName }}</div>
            <div class="att-sub">
              {{ formatSize(att.fileSize) }} · {{ formatTime(att.uploadedAt) }}
            </div>
            <div v-if="att.description" class="att-desc">{{ att.description }}</div>
          </div>
          <!-- readonly 时只展示、不给删除入口。⛔ 默认仍是可删 (prop 缺省 = undefined =
               falsy), 所以既有三个调用点里没显式传 readonly 的行为一个字都没变。 -->
          <el-button v-if="!readonly" text :icon="Delete" @click="handleDelete(att)" :aria-label="localize('common.attachmentlist.aria_label_c49eb9a278d3')" />
        </div>
      </el-card>
    </div>
    <PrivateFilePreview :key="JSON.stringify([entityType, entityId, factoryId])" ref="filePreview" />
  </div>
</template>

<script setup lang="ts">
import { useT } from '@/i18n-pilot/useT';
import { onBeforeUnmount, ref, watch } from 'vue';
import { ElMessage, ElMessageBox } from 'element-plus';
import { Delete } from '@element-plus/icons-vue';
import PrivateFilePreview from './PrivateFilePreview.vue';
import {
  listAttachments,
  deleteAttachment,
  getAttachmentDownloadUrl,
  type Attachment,
  type AttachmentEntityType,
  type AttachmentFileCategory,
} from '@/api/attachment';

const { t: localize } = useT();

interface Props {
  entityType: AttachmentEntityType;
  entityId: string;
  factoryId?: string;
  /** 改变此 key 触发重拉. */
  refreshKey?: number;
  emptyText?: string;
  /**
   * 只读模式 —— 隐藏删除入口, 附件仍然可看可下载。
   *
   * 采购订单详情页的读者是财务 (owner 2026-08-20): 附件本身 (合同 / 报价) 是审批依据,
   * 内容要留; 但**上传 / 删除是采购的动作**, 财务视角下不该出现。
   * ⛔ 这是「按角色隐藏入口」, 不是权限本身 —— 真正的写权限仍由后端 + canWrite 决定。
   */
  readonly?: boolean;
}

const props = defineProps<Props>();
const emit = defineEmits<{
  deleted: [att: Attachment];
  /**
   * 当前附件条数。调用方要据此判断「有没有传凭证」时用。
   *
   * 🔴 2026-08-03: 收货面板的「确认收货入库」按钮此前<b>没有任何 disabled 绑定</b> ——
   * 一个附件都没有也能点, 点完还要过一次二次确认弹窗, 才由服务端返回
   * 「409 确认收货前必须上传供应商供货单或收货凭证」。这个组件当时只 emit deleted,
   * 调用方拿不到条数, 想禁用也无从判断。
   */
  countChange: [count: number];
}>();

const list = ref<Attachment[]>([]);
const thumbnails = ref<Record<string, string>>({});
let loadVersion = 0;
const loading = ref(false);
const error = ref<string | null>(null);
const filePreview = ref<InstanceType<typeof PrivateFilePreview>>();

async function load(): Promise<void> {
  const version = ++loadVersion;
  thumbnails.value = {};
  if (!props.entityId) {
    list.value = [];
    loading.value = false;
    error.value = null;
    emit('countChange', 0);
    return;
  }
  const { entityType, entityId, factoryId } = props;
  loading.value = true;
  error.value = null;
  try {
    const r = await listAttachments(entityType, entityId, factoryId);
    if (version !== loadVersion) return;
    list.value = r.data ?? [];
    emit('countChange', list.value.length);
    if (entityType === 'CUSTOMER_SUPPLIED_RECEIPT') {
      for (const att of list.value.filter(isPhoto)) {
        void loadThumbnail(att.id, factoryId, version);
      }
    }
  } catch (e: unknown) {
    if (version !== loadVersion) return;
    // Issue #750 — 附件区显示"用户数据无效" multi-page bug.
    // 区分两类错误:
    //   (a) factoryId 解析失败 (auth/账号问题) → 友好显示空态, 不要红色 alert 吓客户
    //   (b) API 调用失败 (网络/权限/服务) → 红色 alert
    list.value = [];
    emit('countChange', 0);   // 加载失败时按「没有附件」处理 —— 宁可挡住也别放行没凭证的入库
    const msg = e instanceof Error ? e.message : localize('common.attachmentlist.text_d60dd47457f7');
    const isAuthIssue = /未登录|登录态|绑定工厂|factoryId/i.test(msg);
    if (isAuthIssue) {
      error.value = null; // 走 el-empty 暂无附件
    } else {
      error.value = msg;
    }
  } finally {
    if (version === loadVersion) loading.value = false;
  }
}

async function loadThumbnail(id: string, factoryId: string | undefined, version: number) {
  try {
    const response = await getAttachmentDownloadUrl(id, factoryId);
    if (version === loadVersion && response.data?.url && list.value.some(att => att.id === id)) {
      thumbnails.value[id] = response.data.url;
    }
  } catch {
    // The icon remains available as the entry point for opening the attachment.
  }
}

watch(
  () => [props.entityType, props.entityId, props.factoryId, props.refreshKey],
  () => load(),
  { immediate: true },
);
onBeforeUnmount(() => { loadVersion += 1; });

function isPdf(att: Attachment): boolean {
  return att.fileType?.split(';', 1)[0].trim().toLowerCase() === 'application/pdf'
    || /\.pdf$/i.test(att.fileName);
}

function open(att: Attachment): void {
  const factoryId = props.factoryId;
  const kind = isPdf(att) ? 'pdf' : isPhoto(att) ? 'image'
    : att.fileCategory === 'VIDEO' ? 'video' : 'document';
  void filePreview.value?.open(att.fileName, kind, async () => {
    const response = await getAttachmentDownloadUrl(att.id, factoryId);
    return response.success ? response.data?.url ?? '' : '';
  });
}

function isPhoto(att: Attachment): boolean {
  return att.fileCategory === 'PHOTO' && !isPdf(att);
}

async function handleDelete(att: Attachment): Promise<void> {
  try {
    await ElMessageBox.confirm(localize('common.attachmentlist.text_d75067974d87', { name: att.fileName }), localize('common.attachmentlist.text_36f33adaf094'), {
      confirmButtonText: localize('common.attachmentlist.text_2f9daa828907'),
      cancelButtonText: localize('common.attachmentlist.text_2cd0f3be8738'),
      type: 'warning',
    });
    await deleteAttachment(att.id, props.factoryId);
    delete thumbnails.value[att.id];
    list.value = list.value.filter((x) => x.id !== att.id);
    emit('countChange', list.value.length);
    emit('deleted', att);
    ElMessage.success(localize('common.attachmentlist.text_077a6d37719a'));
  } catch (e: unknown) {
    if (e === 'cancel') return;
    const msg = e instanceof Error ? e.message : localize('common.attachmentlist.text_c228558cf257');
    ElMessage.error(msg);
  }
}

function categoryIcon(c: AttachmentFileCategory): string {
  switch (c) {
    case 'PHOTO':
      return 'IMG';
    case 'VIDEO':
      return 'VIDEO';
    case 'DOCUMENT':
      return 'DOC';
    case 'VOUCHER':
      return 'VOUCHER';
    case 'SIGNATURE':
      return 'SIGN';
    case 'CONTRACT':
      return 'CONTRACT';
    default:
      return 'FILE';
  }
}

function formatSize(b: number): string {
  if (b < 1024) return `${b} B`;
  if (b < 1024 * 1024) return `${(b / 1024).toFixed(1)} KB`;
  return `${(b / 1024 / 1024).toFixed(1)} MB`;
}

function formatTime(iso: string): string {
  try {
    const d = new Date(iso);
    return `${d.getMonth() + 1}/${d.getDate()} ${String(d.getHours()).padStart(2, '0')}:${String(d.getMinutes()).padStart(2, '0')}`;
  } catch {
    return iso;
  }
}

defineExpose({ reload: load });
</script>

<style scoped>
.attachment-list {
  width: 100%;
}
.att-grid {
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.att-card {
  width: 100%;
}
.att-row {
  display: flex;
  align-items: center;
  gap: 12px;
}
.att-thumb {
  border: 0;
  cursor: pointer;
  width: 56px;
  height: 56px;
  border-radius: 6px;
  overflow: hidden;
  background: #f4f4f5;
  flex-shrink: 0;
  display: flex;
  align-items: center;
  justify-content: center;
}
.thumb-icon {
  font-size: 11px;
  font-weight: 700;
  color: #606266;
  text-align: center;
  padding: 0 4px;
}
.thumb-image {
  width: 100%;
  height: 100%;
  object-fit: cover;
}
.att-meta {
  flex: 1;
  min-width: 0;
}
.att-name {
  font-weight: 600;
  font-size: 14px;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.att-sub,
.att-desc {
  font-size: 12px;
  color: #909399;
  margin-top: 2px;
}
.att-desc {
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
</style>
