<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref } from 'vue';
import request from '@/api/request';
import { setFactoryLocale } from '@/i18n/preferences';

const props = defineProps<{ factoryId: string }>();
type Contract = 'shortage' | 'trade-calibers' | 'language';
type Value = boolean | string;
type Preview = {
  status: string;
  message: string;
  resultData?: { configurationContract: Contract; operationId: string };
  confirmableAction?: {
    confirmToken: string;
    expiresAt: string;
    currentValues: Record<string, Value>;
    newValues: Record<string, Value>;
  };
};
type Readback = { operationId: string; label: string; current: Value; undoOf: string | null };
const scope = '/' + encodeURIComponent(props.factoryId);
const endpoint = scope + '/ai-config/assistant';
const abort = new AbortController();
const enabled = ref(false);
const open = ref(false);
const busy = ref(false);
const input = ref('');
const message = ref('');
const card = ref<Preview>();
const receipt = ref<Readback & { contract: Contract }>();

onMounted(async () => {
  try {
    const options = { _silent: true, signal: abort.signal };
    const response = await request.get<{ enabled: boolean }>(endpoint + '/capability', options);
    enabled.value = !abort.signal.aborted && response.data?.enabled === true;
  } catch {
    // The flag is unavailable. Keep the pilot entry closed.
  }
});
onBeforeUnmount(() => abort.abort());

async function run(action: () => Promise<void>): Promise<void> {
  if (busy.value) return;
  busy.value = true;
  message.value = '';
  try {
    await action();
  } catch (error) {
    if (!abort.signal.aborted) {
      message.value = error instanceof Error ? error.message : '暂时无法核对操作结果，请稍后重试。';
    }
  } finally {
    busy.value = false;
  }
}

function showPreview(response: Preview): void {
  message.value = response.message;
  card.value = response.status === 'PREVIEW' && response.confirmableAction && response.resultData
    ? response : undefined;
}

function preview(): Promise<void> {
  const utterance = input.value.trim();
  if (!utterance) return Promise.resolve();
  return run(async () => {
    card.value = undefined;
    const response = await request.post<Preview>(scope + '/ai-intents/execute', {
      intentCode: 'FACTORY_CONFIG_AGENT', sourceScope: 'factory_config_assistant',
      previewOnly: true, userInput: utterance,
    }, { signal: abort.signal });
    if (!abort.signal.aborted) showPreview(response.data);
  });
}

function confirm(): Promise<void> {
  const action = card.value?.confirmableAction;
  const target = card.value?.resultData;
  if (!action || !target) return Promise.resolve();
  return run(async () => {
    if (Date.parse(action.expiresAt) <= Date.now()) {
      card.value = undefined;
      message.value = '预览已过期，请重新预览。';
      return;
    }
    const response = await request.post<Readback>(endpoint + '/' + target.configurationContract + '/confirm',
      undefined, { headers: { 'X-Cretas-Confirmation-Token': action.confirmToken }, signal: abort.signal });
    if (abort.signal.aborted) return;
    receipt.value = { ...response.data, contract: target.configurationContract };
    if (target.configurationContract === 'language') setFactoryLocale(response.data.current);
    card.value = undefined;
    message.value = response.message;
  });
}

function cancel(): Promise<void> {
  const action = card.value?.confirmableAction;
  const target = card.value?.resultData;
  if (!action || !target) return Promise.resolve();
  return run(async () => {
    if (Date.parse(action.expiresAt) <= Date.now()) {
      card.value = undefined;
      message.value = '预览已过期。';
      return;
    }
    const response = await request.post<{ cancelled: boolean }>(endpoint + '/' + target.configurationContract + '/cancel',
      undefined, { headers: { 'X-Cretas-Confirmation-Token': action.confirmToken }, signal: abort.signal });
    if (!abort.signal.aborted) {
      card.value = undefined;
      message.value = response.data.cancelled ? '预览已取消。' : '预览已经结束，请核对操作结果。';
    }
  });
}

function undo(): Promise<void> {
  const committed = receipt.value;
  if (!committed || committed.undoOf) return Promise.resolve();
  return run(async () => {
    const response = await request.post<Preview>(
      endpoint + '/' + committed.contract + '/receipts/' + committed.operationId + '/undo',
      undefined, { signal: abort.signal });
    if (!abort.signal.aborted) showPreview(response.data);
  });
}

function display(value: Value | undefined): string | undefined {
  if (typeof value === 'boolean') return value ? '开启' : '关闭';
  return value;
}
</script>

<template>
  <template v-if="enabled">
    <el-button class="config-assistant-launch" type="primary" @click="open = true">AI 配置助手</el-button>
    <el-drawer v-model="open" title="AI 配置助手" size="min(420px, 100vw)" :close-on-click-modal="false">
      <form class="config-assistant-form" @submit.prevent="preview">
        <label for="factory-config-utterance">要修改什么设置？</label>
        <el-input id="factory-config-utterance" v-model="input" type="textarea" :maxlength="1000"
          :disabled="busy" placeholder="缺料开工、交易口径或工厂默认语言" />
        <el-button native-type="submit" :loading="busy" :disabled="!input.trim()">预览</el-button>
      </form>
      <p v-if="message" role="status">{{ message }}</p>
      <section v-if="card?.confirmableAction" aria-label="配置变更预览">
        <dl>
          <template v-for="(value, label) in card.confirmableAction.newValues" :key="label">
            <dt>{{ label }}</dt>
            <dd>当前 {{ display(card.confirmableAction.currentValues[label]) }}</dd>
            <dd>确认后 {{ display(value) }}</dd>
          </template>
        </dl>
        <el-button type="primary" :loading="busy" @click="confirm">确认变更</el-button>
        <el-button :disabled="busy" @click="cancel">取消</el-button>
      </section>
      <section v-else-if="receipt" aria-label="已读回的工厂设置">
        <p>{{ receipt.label }} · {{ display(receipt.current) }}</p>
        <el-button v-if="!receipt.undoOf" :loading="busy" @click="undo">预览撤销</el-button>
      </section>
    </el-drawer>
  </template>
</template>

<style scoped>
.config-assistant-launch {
  position: fixed;
  right: 24px;
  bottom: 84px;
  z-index: 100;
}
.config-assistant-form {
  display: grid;
  gap: 12px;
}
</style>
