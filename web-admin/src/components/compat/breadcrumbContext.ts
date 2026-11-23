import type { Component, InjectionKey, Ref } from 'vue';
export const breadcrumbSeparator = Symbol('CompatBreadcrumb') as InjectionKey<{
  text: Ref<string | undefined>; icon: Ref<string | Component | undefined>;
}>;
