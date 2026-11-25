<script setup lang="ts">
/**
 * P2 菜单搜索（统一原型 #uni-tools 的「菜单搜索 Ctrl+K」）。
 * 只搜**当前账号侧栏里看得见的**叶子（父组件传入已过滤的菜单树），不另判权限；
 * 结果带「组 › 项」路径，支持中文、全拼、首字母。
 */
import { computed, nextTick, onBeforeUnmount, onMounted, ref } from 'vue';
import { translateNavigation as t } from '@/i18n/navigation';
import type { MenuItem } from './menuConfig';
import { matchesAnyTextOrPinyin, ensurePinyin, pinyinLoadError } from '@/utils/pinyinSearch';
import { useT } from '@/i18n-pilot/useT';

const { t: tc } = useT();

const props = defineProps<{
  menu: readonly MenuItem[];
  collapsed: boolean;
  titleForItem: (item: MenuItem) => string;
}>();
const emit = defineEmits<{ (e: 'select', path: string): void }>();

interface Entry { path: string; title: string; trail: string; sourceTitle: string }

const visible = ref(false);
const query = ref('');
const activeIndex = ref(0);
const inputRef = ref<{ focus: () => void } | null>(null);

const entries = computed<Entry[]>(() => {
  const out: Entry[] = [];
  const seen = new Set<string>();
  const walk = (items: readonly MenuItem[], parents: string[]) => {
    for (const item of items) {
      const title = props.titleForItem(item);
      if (item.children?.length) walk(item.children, [...parents, title]);
      // 同一 path 只留第一处（F006 演示菜单与正式菜单可能同路径；审查 #1692 第 5 条）
      else if (!seen.has(item.path)) {
        seen.add(item.path);
        out.push({ path: item.path, title, trail: parents.join(' › '), sourceTitle: item.title });
      }
    }
  };
  walk(props.menu, []);
  return out;
});

const results = computed<Entry[]>(() => {
  const q = query.value.trim();
  if (!q) return entries.value.slice(0, 30);
  return entries.value.filter((e) => matchesAnyTextOrPinyin([e.title, e.trail, e.sourceTitle], q)).slice(0, 30);
});

async function open(): Promise<void> {
  query.value = '';
  activeIndex.value = 0;
  visible.value = true;
  // 首次打开才加载拼音库；失败由 pinyinLoadError 在列表区显示，继续输入会重试
  void ensurePinyin().catch(() => {});
  await nextTick();
  inputRef.value?.focus();
}

function choose(entry: Entry | undefined): void {
  if (!entry) return;
  visible.value = false;
  emit('select', entry.path);
}

function onInputKeydown(event: KeyboardEvent): void {
  if (event.key === 'ArrowDown') {
    event.preventDefault();
    activeIndex.value = Math.min(activeIndex.value + 1, results.value.length - 1);
  } else if (event.key === 'ArrowUp') {
    event.preventDefault();
    activeIndex.value = Math.max(activeIndex.value - 1, 0);
  } else if (event.key === 'Enter') {
    event.preventDefault();
    choose(results.value[activeIndex.value]);
  }
}

function onGlobalKeydown(event: KeyboardEvent): void {
  if ((event.ctrlKey || event.metaKey) && event.key.toLowerCase() === 'k') {
    event.preventDefault();
    void open();
  }
}

onMounted(() => window.addEventListener('keydown', onGlobalKeydown));
onBeforeUnmount(() => window.removeEventListener('keydown', onGlobalKeydown));

defineExpose({ open });
</script>

<template>
  <button
    type="button"
    class="menu-search-trigger"
    :class="{ 'is-collapsed': collapsed }"
    :aria-label="t('nav.search.shortcut')"
    :title="t('nav.search.shortcut')"
    @click="open"
  >
    <UIcon name="i-lucide-search" class="menu-search-icon" />
    <span v-if="!collapsed" class="menu-search-text">{{ t('nav.search.label') }}</span>
    <UKbd v-if="!collapsed" value="Ctrl K" size="sm" />
  </button>

  <el-dialog
    v-model="visible"
    :title="t('nav.search.label')"
    width="520px"
    append-to-body
    class="menu-search-dialog"
    :show-close="true"
    @opened="inputRef?.focus()"
  >
    <el-input
      ref="inputRef"
      v-model="query"
      :placeholder="t('nav.search.placeholder')"
      clearable
      @input="activeIndex = 0"
      @keydown="onInputKeydown"
    />
    <ul v-if="results.length" class="menu-search-results" role="listbox" :aria-label="t('nav.search.results')">
      <li
        v-for="(entry, index) in results"
        :key="entry.path"
        role="option"
        :aria-selected="index === activeIndex"
        :class="{ 'is-active': index === activeIndex }"
        @mouseenter="activeIndex = index"
        @click="choose(entry)"
      >
        <span class="menu-search-title">{{ entry.title }}</span>
        <span v-if="entry.trail" class="menu-search-trail">{{ entry.trail }}</span>
      </li>
    </ul>
    <p v-else-if="pinyinLoadError" class="menu-search-empty" role="alert">
      {{ tc('common.listemptystate.text_d39b4373a235', { detail: pinyinLoadError instanceof Error ? pinyinLoadError.message : String(pinyinLoadError) }) }}
    </p>
    <p v-else class="menu-search-empty">{{ t('nav.search.empty', { query }) }}</p>
  </el-dialog>
</template>

<style scoped>
.menu-search-trigger {
  display: flex;
  align-items: center;
  gap: 8px;
  width: calc(100% - 24px);
  height: 34px;
  margin: 0 12px 4px;
  padding: 0 10px;
  border: 1px solid var(--cs-border);
  border-radius: var(--cs-radius-sm, 6px);
  background: var(--cs-surface);
  color: var(--cs-muted);
  font: inherit;
  font-size: 13px;
  cursor: pointer;
  transition: background-color var(--cs-duration-fast, 140ms), color var(--cs-duration-fast, 140ms), border-color var(--cs-duration-fast, 140ms);
}
.menu-search-trigger:hover,
.menu-search-trigger:focus-visible {
  background: var(--cs-primary-soft);
  border-color: var(--cs-primary);
  color: var(--cs-primary);
  outline: none;
}
.menu-search-trigger.is-collapsed {
  justify-content: center;
  padding: 0;
  width: 40px;
  margin: 0 12px 4px;
}
.menu-search-icon { font-size: 14px; flex: none; }
.menu-search-text { flex: 1; text-align: left; }
.menu-search-results {
  list-style: none;
  margin: 12px 0 0;
  padding: 0;
  max-height: 360px;
  overflow: auto;
}
.menu-search-results li {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 12px;
  padding: 8px 10px;
  border-radius: var(--cs-radius-sm, 6px);
  cursor: pointer;
}
.menu-search-results li.is-active { background: var(--cs-primary-soft, #edf4fb); color: var(--cs-primary, #1b65a8); }
.menu-search-title { font-weight: 500; }
.menu-search-trail { color: var(--cs-muted, #526278); font-size: 12px; white-space: nowrap; }
.menu-search-empty { margin-top: 12px; color: var(--cs-muted, #526278); }
</style>
