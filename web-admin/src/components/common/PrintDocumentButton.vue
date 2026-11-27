<script setup lang="ts">
import { computed, ref, watch } from 'vue';
import { useT } from '@/i18n-pilot/useT';
import { translateUnitLabel } from '@/i18n/unitLabels';
import { useAuthStore } from '@/store/modules/auth';
import { renderPrintDocument, type PrintableDocument, type PrintPaper } from './printDocument';

const props = defineProps<{
  kind: 'inbound' | 'outbound' | 'delivery';
  loadDocument: () => PrintableDocument | null | Promise<PrintableDocument | null>;
}>();
const auth = useAuthStore();
const { t } = useT();
const visible = ref(false);
const loading = ref(false);
const ready = ref(false);
const error = ref('');
const paper = ref<PrintPaper>('a4');
const document = ref<PrintableDocument | null>(null);
const frame = ref<HTMLIFrameElement>();
let requestVersion = 0;
const title = computed(() => t(`print-documents.${props.kind}`));
const html = computed(() => document.value && renderPrintDocument({
  ...document.value,
  lines: document.value.lines.map(line => ({ ...line, unit: translateUnitLabel(line.unit) })),
}, auth.factoryName, {
  title: title.value,
  number: t('print-documents.number'),
  date: t('print-documents.date'),
  party: t(props.kind === 'inbound' ? 'print-documents.supplier' : 'print-documents.customer'),
  name: t('print-documents.item'),
  quantity: t(props.kind === 'inbound' ? 'print-documents.received-quantity' : 'print-documents.shipped-quantity'),
  unit: t('print-documents.unit'),
}, paper.value));

watch(html, () => { ready.value = false; }, { flush: 'sync' });
watch(() => auth.factoryId, () => { visible.value = false; });
watch(visible, opened => {
  if (opened) return;
  ++requestVersion;
  loading.value = false;
  document.value = null;
}, { flush: 'sync' });

async function open() {
  const version = ++requestVersion;
  const factory = auth.factoryId;
  visible.value = true;
  paper.value = 'a4';
  loading.value = true;
  error.value = '';
  document.value = null;
  try {
    const result = await props.loadDocument();
    if (version !== requestVersion || factory !== auth.factoryId) return;
    if (!result?.number || !result.lines.length) {
      error.value = t('print-documents.no-lines');
      return;
    }
    document.value = result;
  } catch {
    if (version === requestVersion) error.value = t('print-documents.load-error');
  } finally {
    if (version === requestVersion) loading.value = false;
  }
}

function print() {
  const target = frame.value?.contentWindow;
  if (!ready.value || !target) return;
  target.focus();
  target.print();
}
</script>

<template>
  <UButton size="xs" color="neutral" variant="link" icon="i-lucide-printer" data-testid="document-print-open" @click="open">
    {{ t('print-documents.print') }}
  </UButton>
  <el-dialog v-if="visible" v-model="visible" :title="title" width="min(780px, calc(100vw - 32px))" append-to-body>
    <div v-if="loading" role="status">{{ t('print-documents.loading') }}</div>
    <el-alert v-else-if="error" :title="error" type="error" :closable="false" show-icon />
    <template v-else-if="html">
      <el-radio-group v-model="paper" :aria-label="t('print-documents.paper')">
        <el-radio-button value="a4">A4</el-radio-button>
        <el-radio-button value="thermal">{{ t('print-documents.thermal') }}</el-radio-button>
      </el-radio-group>
      <iframe :key="html" ref="frame" :srcdoc="html" :title="title" class="document-preview" @load="ready = true" />
    </template>
    <template #footer>
      <el-button @click="visible = false">{{ t('print-documents.close') }}</el-button>
      <el-button type="primary" :disabled="!ready || !html" data-testid="document-print-confirm" @click="print">{{ t('print-documents.print') }}</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.document-preview {
  display: block;
  width: 100%;
  height: min(48vh, 420px);
  margin-top: 12px;
  border: 1px solid var(--el-border-color);
  background: white;
}
</style>
