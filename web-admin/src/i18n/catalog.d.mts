export interface LocaleMessages {
  [key: string]: string | LocaleMessages;
}

export function expandCatalogs(catalogs: Record<string, string>): LocaleMessages;
