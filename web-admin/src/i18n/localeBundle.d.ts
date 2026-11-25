declare module 'virtual:cretas-element-locales' {
  export const packs: Record<string, import('element-plus/es/locale').Language | undefined>;
}

declare module 'virtual:cretas-pilot-fallback' {
  export const catalogs: Record<string, Record<string, string>>;
}

declare module 'virtual:cretas-shared-catalogs' {
  export const defaultShared: Record<string, string>;
  export const lazyShared: Record<string, () => Promise<string>>;
}
