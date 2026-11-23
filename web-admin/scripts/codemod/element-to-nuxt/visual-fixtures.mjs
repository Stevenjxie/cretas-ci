const tenant = 'LSMDEMO';
const entityNames = new Set(['productionPlan', 'purchaseOrder', 'salesOrder', 'returnOrder']);

export function visualPostFixture(method, pathname) {
  if (method !== 'POST') return undefined;
  const prefix = '/api/mobile/' + tenant + '/';
  if (!pathname.startsWith(prefix)) return undefined;
  const endpoint = pathname.slice(prefix.length);
  let data;
  if (endpoint === 'activity-events' || endpoint === 'client-errors' || endpoint === 'attachments/batch-3chip-counts') data = {};
  else if (endpoint.startsWith('list-summary/')) {
    const entityType = endpoint.slice('list-summary/'.length);
    if (!entityNames.has(entityType)) return undefined;
    data = { entityType, stats: [{ label: '记录数', value: 3, format: 'number' }] };
  } else return undefined;
  return { success: true, data, message: 'OK' };
}
