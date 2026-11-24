<template>
  <div class="completeness-list">
    <section v-for="group in groups" :key="group.id" :aria-label="group.label" class="completeness-list__group">
      <h4>{{ group.label }}</h4>
      <ul>
        <li v-for="(issue, index) in group.issues" :key="index">
          <button
            v-if="locatable && issue.nodeId"
            type="button"
            class="completeness-list__item completeness-list__link"
            @click="$emit('locate', issue)"
          >
            <span>{{ message(issue) }}</span>
            <small>{{ action(issue) }}</small>
          </button>
          <div v-else class="completeness-list__item">
            <span>{{ message(issue) }}</span>
            <small>{{ action(issue) }}</small>
          </div>
        </li>
      </ul>
    </section>
  </div>
</template>

<script setup lang="ts">
import { useT } from '@/i18n-pilot/useT';
import type { WorkflowCompletenessGroup, WorkflowCompletenessIssue } from './types';

withDefaults(defineProps<{ groups: WorkflowCompletenessGroup[]; locatable?: boolean }>(), {
  locatable: false,
});
defineEmits<{ locate: [issue: WorkflowCompletenessIssue] }>();

const prefix = 'production.workflow_completeness.';
const { t } = useT();

function message(issue: WorkflowCompletenessIssue): string {
  if (!issue.messageKey) return issue.message ?? '';
  const values = { ...issue.parameters };
  if (values.item) values.item = t(prefix + 'named_item', values);
  if (values.itemKey) values.item = t(prefix + values.itemKey);
  const text = t(prefix + issue.messageKey, values);
  return values.node ? t(prefix + 'named_node', { node: values.node, message: text }) : text;
}

function action(issue: WorkflowCompletenessIssue): string {
  return issue.actionKey ? t(prefix + issue.actionKey, issue.parameters ?? {}) : issue.action ?? '';
}
</script>

<style scoped>
.completeness-list { display: grid; gap: 12px; }
.completeness-list__group h4 {
  margin: 0 0 4px;
  padding: 4px 8px;
  color: var(--el-text-color-primary);
  font-size: 13px;
  font-weight: 650;
}
.completeness-list__group ul { margin: 0; padding: 0; list-style: none; }
.completeness-list__item {
  display: grid;
  gap: 2px;
  width: 100%;
  padding: 6px 8px;
  overflow-wrap: anywhere;
  text-align: left;
  line-height: 1.45;
  color: var(--el-text-color-primary);
  font-size: 13px;
}
.completeness-list__item small { color: var(--el-text-color-regular); font-size: 12px; }
.completeness-list__link {
  border: 0;
  border-radius: 6px;
  background: transparent;
  cursor: pointer;
  font-family: inherit;
}
.completeness-list__link:hover { background: var(--el-color-primary-light-9); }
.completeness-list__link:focus-visible { outline: 2px solid var(--el-color-primary); outline-offset: -2px; }
</style>
