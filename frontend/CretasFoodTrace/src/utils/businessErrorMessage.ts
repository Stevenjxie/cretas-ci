import i18n from 'i18next';

const MATERIAL_BATCH_STATUSES = [
  'IN_STOCK', 'AVAILABLE', 'FRESH', 'FROZEN', 'DEPLETED', 'USED_UP',
  'EXPIRED', 'INSPECTING', 'SCRAPPED', 'RESERVED', 'PRODUCING_RESERVED', 'DEFECTIVE',
] as const;

const BUSINESS_ERROR_KEYS: Record<string, string> = {
  BOM_PACKAGING_REQUIRED: 'errors:business.bomPackagingRequired',
  BOM_SKU_NET_CONTENT_REQUIRED: 'errors:business.bomSkuNetContentRequired',
  ...Object.fromEntries(MATERIAL_BATCH_STATUSES.map(status => [
    `MATERIAL_BATCH_${status}`,
    `errors:business.materialBatch.${status.toLowerCase()}`,
  ])),
};

function dynamicDetail(raw: string): string | null {
  const match = raw.match(/(?:批次|batch(?:\s+number)?|SKU)\s*[：:#]?\s*([A-Za-z0-9][A-Za-z0-9_-]{1,})/i);
  return match?.[1] ?? null;
}

export function businessErrorMessage(
  code: string | null | undefined,
  rawMessage: string | null | undefined,
  translate: (key: string) => string = key => i18n.t(key),
): string | null {
  const raw = rawMessage?.trim();
  const key = code ? BUSINESS_ERROR_KEYS[code] : undefined;
  if (!key) return raw || null;
  const translated = translate(key);
  if (!raw) return translated;
  const detail = dynamicDetail(raw);
  return detail ? `${translated}（${detail}）` : translated;
}

export const MATERIAL_BATCH_ERROR_CODES = MATERIAL_BATCH_STATUSES.map(status => `MATERIAL_BATCH_${status}`);
export const BUSINESS_ERROR_CODES = [
  'BOM_PACKAGING_REQUIRED',
  'BOM_SKU_NET_CONTENT_REQUIRED',
  ...MATERIAL_BATCH_ERROR_CODES,
];

export function isKnownBusinessErrorCode(code: string | null | undefined): boolean {
  return typeof code === 'string' && BUSINESS_ERROR_CODES.includes(code);
}
