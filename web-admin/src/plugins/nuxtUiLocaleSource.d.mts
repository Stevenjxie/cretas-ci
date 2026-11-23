export interface NuxtUiLocale {
  name: string;
  code: string;
  messages: Record<string, Record<string, unknown>>;
}
export const packs: Record<string, NuxtUiLocale | undefined>;
