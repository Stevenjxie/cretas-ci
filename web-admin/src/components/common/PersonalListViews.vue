<script setup lang="ts">
import { computed, ref, watch } from 'vue';
import { useT } from '@/i18n-pilot/useT';
import { useAuthStore } from '@/store/modules/auth';
import type { ListViewState } from './personalListViews';

const props = defineProps<{
  listId: string;
  columns: ReadonlyArray<{ id: string; label: string }>;
  sorts: ReadonlyArray<{ id: string; label: string }>;
  filters: Record<string, string>;
  layout: Pick<ListViewState, 'columns' | 'sort'>;
}>();
const emit = defineEmits<{ apply: [state: ListViewState]; reset: [] }>();
const { t } = useT();
const auth = useAuthStore();
const storageKey = computed(() => auth.factoryId && auth.user?.id != null
  ? `cretas:list-views:v1:${JSON.stringify([auth.factoryId, auth.user.id, props.listId])}` : '');
type NamedView = ListViewState & { name: string };
const views = ref<NamedView[]>([]);
const active = ref('');
const editing = ref(false);
const name = ref('');
const error = ref('');
const draft = ref<Pick<ListViewState, 'columns' | 'sort'>>({ columns: [], sort: '' });

function readViews(): NamedView[] {
  const parsed: unknown = JSON.parse(localStorage.getItem(storageKey.value) ?? '[]');
  if (!Array.isArray(parsed)) throw new Error('Invalid list views');
  return parsed.filter((entry): entry is NamedView =>
    entry && typeof entry.name === 'string' && entry.name.trim()
    && Array.isArray(entry.columns) && entry.columns.every((id: unknown) => typeof id === 'string')
    && typeof entry.sort === 'string' && entry.filters && typeof entry.filters === 'object'
    && Object.values(entry.filters).every(value => typeof value === 'string'));
}

watch(storageKey, (key, previous) => {
  views.value = [];
  active.value = '';
  editing.value = false;
  error.value = '';
  if (previous) emit('reset');
  if (!key) return;
  try {
    views.value = readViews();
  } catch {
    error.value = t('list-views.storage-error');
  }
}, { immediate: true });

const matches = (view: ListViewState) => view.sort === props.layout.sort
  && view.columns.length === props.layout.columns.length
  && view.columns.every(id => props.layout.columns.includes(id))
  && Object.entries(props.filters).every(([key, value]) => view.filters[key] === value);
const selected = computed(() => views.value.some(view => view.name === active.value && matches(view)) ? active.value : '');
const isDefault = computed(() => !props.layout.sort
  && props.columns.every(column => props.layout.columns.includes(column.id))
  && Object.values(props.filters).every(value => !value));
const replacing = computed(() => views.value.some(view => view.name === name.value.trim()));

function choose(event: Event) {
  const value = (event.target as HTMLSelectElement).value;
  active.value = value.slice('saved:'.length);
  const view = views.value.find(item => item.name === active.value);
  if (!view) { emit('reset'); return; }
  const columns = props.columns.filter(column => view.columns.includes(column.id)).map(column => column.id);
  const filters = Object.fromEntries(Object.keys(props.filters).map(key => [key, view.filters[key] ?? '']));
  emit('apply', {
    columns: columns.length ? columns : props.columns.map(column => column.id),
    sort: props.sorts.some(sort => sort.id === view.sort) ? view.sort : '',
    filters,
  });
}

function configure() {
  name.value = selected.value;
  draft.value = { columns: [...props.layout.columns], sort: props.layout.sort };
  editing.value = true;
}

function apply(save: boolean) {
  if (!draft.value.columns.length) return;
  const state = { columns: [...draft.value.columns], sort: draft.value.sort, filters: { ...props.filters } };
  if (save) {
    const viewName = name.value.trim();
    if (!viewName || !storageKey.value) return;
    try {
      const named = { ...state, name: viewName };
      const next = [...readViews().filter(view => view.name !== viewName), named];
      localStorage.setItem(storageKey.value, JSON.stringify(next));
      views.value = next;
      active.value = viewName;
      error.value = '';
    } catch {
      error.value = t('list-views.storage-error');
      return;
    }
  }
  emit('apply', state);
  editing.value = false;
}
</script>

<template>
  <div v-if="storageKey" class="list-view-controls">
    <select class="view-select" :aria-label="t('list-views.personal')" data-testid="list-view-select" :value="selected ? `saved:${selected}` : isDefault ? '' : 'current'" @change="choose">
      <option value="current" disabled>{{ t('list-views.current') }}</option>
      <option value="">{{ t('list-views.default') }}</option>
      <option v-for="view in views" :key="view.name" :value="`saved:${view.name}`">{{ view.name }}</option>
    </select>
    <UButton color="neutral" variant="outline" data-testid="list-view-configure" @click="configure">{{ t('list-views.configure') }}</UButton>
    <span v-if="error && !editing" role="alert">{{ error }}</span>

    <UModal v-if="editing" v-model:open="editing" :title="t('list-views.configure')" :description="t('list-views.storage-hint')">
      <template #body>
        <fieldset class="view-columns">
          <legend>{{ t('list-views.columns') }}</legend>
          <label v-for="column in columns" :key="column.id">
            <input v-model="draft.columns" type="checkbox" :value="column.id" />
            {{ column.label }}
          </label>
        </fieldset>
        <label class="view-field">
          {{ t('list-views.sort') }}
          <select v-model="draft.sort" class="view-select" data-testid="list-view-sort">
            <option value="">{{ t('list-views.default') }}</option>
            <option v-for="sort in sorts" :key="sort.id" :value="sort.id">{{ sort.label }}</option>
          </select>
        </label>
        <label class="view-field">
          {{ t('list-views.name') }}
          <input v-model="name" class="view-select" maxlength="60" data-testid="list-view-name" />
        </label>
        <p>{{ t('list-views.storage-hint') }}</p>
        <p v-if="error" role="alert">{{ error }}</p>
      </template>
      <template #footer>
        <UButton color="neutral" variant="outline" :disabled="!draft.columns.length" @click="apply(false)">{{ t('list-views.apply') }}</UButton>
        <UButton :disabled="!draft.columns.length || !name.trim()" data-testid="list-view-save" @click="apply(true)">{{ t(replacing ? 'list-views.replace' : 'list-views.save') }}</UButton>
      </template>
    </UModal>
  </div>
</template>

<style scoped>
.list-view-controls, .view-columns { display: flex; flex-wrap: wrap; gap: 8px 12px; align-items: center; }
.view-field { display: grid; gap: 4px; margin-top: 12px; }
.view-select { border: 1px solid var(--cs-border); background: var(--cs-surface); color: var(--cs-text); border-radius: 6px; padding: 5px 8px; max-width: 100%; }
</style>
