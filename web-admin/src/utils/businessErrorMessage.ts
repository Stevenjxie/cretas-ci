export type BusinessErrorTranslator = (key: string) => string;

const STATUS_CODES = [
  'IN_STOCK', 'AVAILABLE', 'FRESH', 'FROZEN', 'DEPLETED', 'USED_UP',
  'EXPIRED', 'INSPECTING', 'SCRAPPED', 'RESERVED', 'PRODUCING_RESERVED', 'DEFECTIVE',
] as const;

const ERROR_KEYS: Record<string, string> = {
  BOM_PACKAGING_REQUIRED: 'errors.business.bom_packaging_required',
  BOM_SKU_NET_CONTENT_REQUIRED: 'errors.business.bom_sku_net_content_required',
  ...Object.fromEntries(STATUS_CODES.map(status => [
    `MATERIAL_BATCH_${status}`,
    `errors.business.material_batch_${status.toLowerCase()}`,
  ])),
};

function dynamicDetail(raw: string): string | null {
  const match = raw.match(/(?:批次|batch(?:\s+number)?|SKU)\s*[：:#]?\s*([A-Za-z0-9][A-Za-z0-9_-]{1,})/i);
  return match?.[1] ?? null;
}

/** Translate known business codes while retaining an informative server detail. */
export function businessErrorMessage(
  code: string | null | undefined,
  rawMessage: string | null | undefined,
  translate: BusinessErrorTranslator,
): string | null {
  const raw = rawMessage?.trim();
  const key = code ? ERROR_KEYS[code] : undefined;
  if (!key) return raw || null;
  const translated = translate(key);
  if (!raw) return translated;
  const detail = dynamicDetail(raw);
  return detail ? `${translated}（${detail}）` : translated;
}

export const MATERIAL_BATCH_ERROR_CODES = STATUS_CODES.map(status => `MATERIAL_BATCH_${status}`);
export const BUSINESS_ERROR_CODES = [
  'BOM_PACKAGING_REQUIRED',
  'BOM_SKU_NET_CONTENT_REQUIRED',
  ...MATERIAL_BATCH_ERROR_CODES,
];

export function isKnownBusinessErrorCode(code: string | null | undefined): boolean {
  return typeof code === 'string' && BUSINESS_ERROR_CODES.includes(code);
}
