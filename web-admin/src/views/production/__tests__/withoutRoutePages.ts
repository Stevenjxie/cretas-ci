import type { RouteRecordRaw } from 'vue-router';

const Blank = { template: '<div />' };

// Keep the real paths and metadata. First navigation cannot start a page import
// that outlives the test environment.
export function withoutPages(routes: readonly RouteRecordRaw[]): RouteRecordRaw[] {
  return routes.map(route => ({
    ...route,
    ...(route.component ? { component: Blank } : {}),
    ...(route.components ? { components: Object.fromEntries(Object.keys(route.components).map(name => [name, Blank])) } : {}),
    ...(route.children ? { children: withoutPages(route.children) } : {}),
  })) as RouteRecordRaw[];
}
