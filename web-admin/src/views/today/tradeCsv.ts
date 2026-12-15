export interface FeeDetail {
  feeNumber: string;
  amount: string | null;
  status: 'ALLOCATED' | 'CANNOT_ALLOCATE';
  lines: { batchNumber: string | null; netKg: string | null; allocated: string | null }[];
}

function quote(value: string) {
  const safe = /^[\s\u0000-\u001f]*[=+@-]/.test(value) ? "'" + value : value;
  return '"' + safe.replaceAll('"', '""') + '"';
}

export function tradeCsv(detail: FeeDetail, t: (key: string) => string) {
  const columns = ['number', 'amount', 'status', 'batch', 'weight', 'share'].map(key => t('trade.' + key));
  const rows = detail.lines.map(line => [
    detail.feeNumber, detail.amount ?? t('trade.masked'), t('trade.' + detail.status),
    line.batchNumber ?? t('trade.unknown'), line.netKg ?? t('trade.unknown'),
    detail.status === 'CANNOT_ALLOCATE' ? '' : line.allocated ?? t('trade.masked'),
  ]);
  return '\uFEFF' + [columns, ...rows].map(row => row.map(quote).join(',')).join('\r\n');
}
