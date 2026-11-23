<script setup lang="ts">
type Column = number | { span?: number; offset?: number; pull?: number; push?: number };
const props = defineProps<{
  span?: number; offset?: number; push?: number; pull?: number; tag?: string; xs?: Column; sm?: Column; md?: Column; lg?: Column; xl?: Column;
}>();
function styles() {
  const base = { span: props.span ?? 24, offset: props.offset ?? 0, push: props.push ?? 0, pull: props.pull ?? 0 };
  return Object.fromEntries(Object.entries({ base, xs: props.xs, sm: props.sm, md: props.md, lg: props.lg, xl: props.xl }).flatMap(([name, setting]) => {
    if (setting == null) return [];
    const column = typeof setting === 'number' ? { ...base, span: setting } : { ...base, ...setting };
    return [['span', column.span], ['offset', column.offset], ['shift', column.push - column.pull]]
      .map(([key, value]) => [`--${name}-${key}`, `${Number(value) / 24 * 100}%`]);
  }));
}
</script>
<template>
  <component :is="tag || 'div'" class="compat-column" :class="{ 'compat-xs': xs != null, 'compat-sm': sm != null, 'compat-md': md != null, 'compat-lg': lg != null, 'compat-xl': xl != null }" :style="styles()"><slot /></component>
</template>
<style scoped>
.compat-column {
  box-sizing: border-box;
  flex: 0 0 var(--col-span, var(--base-span));
  max-width: var(--col-span, var(--base-span));
  margin-inline-start: var(--col-offset, var(--base-offset));
  padding-inline: calc(var(--compat-gutter, 0px) / 2);
  position: relative;
  inset-inline-start: var(--col-shift, var(--base-shift));
}
@media (width < 768px) {
  .compat-xs { --col-span: var(--xs-span); --col-offset: var(--xs-offset); --col-shift: var(--xs-shift); }
}
@media (width >= 768px) {
  .compat-sm { --col-span: var(--sm-span); --col-offset: var(--sm-offset); --col-shift: var(--sm-shift); }
}
@media (width >= 992px) {
  .compat-md { --col-span: var(--md-span); --col-offset: var(--md-offset); --col-shift: var(--md-shift); }
}
@media (width >= 1200px) {
  .compat-lg { --col-span: var(--lg-span); --col-offset: var(--lg-offset); --col-shift: var(--lg-shift); }
}
@media (width >= 1920px) {
  .compat-xl { --col-span: var(--xl-span); --col-offset: var(--xl-offset); --col-shift: var(--xl-shift); }
}
</style>
