import assert from 'node:assert/strict';

// Same one-step port workflow as scripts/stage/smoke.mjs. Never edit factory settings.
export async function production(api, run) {
  const date = new Intl.DateTimeFormat('sv-SE', { timeZone: 'Asia/Shanghai' }).format(new Date());
  const raw = { id: 'RMT-F006-001', name: 'Stage raw material', code: 'STAGE-RM' };
  // Establish reportable workshop stock through the current inventory entry point.
  const workshop = 'd5914dcb-c797-42dd-964c-da639e1375aa';
  const packaging = 'RMT-F006-TEST-003';
  await api('/material-batches/opening', {
    batchKey: run,
    items: [
      { materialTypeId: raw.id, warehouseId: workshop, quantity: 100, quantityUnit: 'kg', unitPrice: 12 },
      { materialTypeId: packaging, warehouseId: workshop, quantity: 100, quantityUnit: '个', unitPrice: 2 },
    ],
  });
  const product = await api('/product-types', {
    code: run, name: run, unit: 'kg',
    netContentQuantity: 1000, netContentUnit: 'g', shelfLifeDays: 30, productCategory: 'FINISHED_PRODUCT', isActive: true,
  });
  assert(product.id, 'New product ID missing');
  const material = (id, kind, item, x) => ({
    id, kind, position: { x, y: 0 },
    data: { name: item.name, skuId: item.id, skuCode: item.code, baseUnit: 'kg', bound: true },
  });
  const workflow = '/product-process-workflows/' + product.id;
  const draft = await api(workflow + '/draft', {
    schemaVersion: 1,
    nodes: [
      material('raw', 'RAW_MATERIAL', raw, 0),
      { id: 'cook', kind: 'PROCESS', position: { x: 260, y: 0 }, data: {
        workProcessId: 'WP-F006-STAGE-4', processName: '气调包装', reportingSelectionMode: 'ACTUAL_IO',
        inputUnit: 'kg', outputUnit: 'kg', conversionRule: { mode: 'ACTUAL_WEIGHT' },
        ports: [
          { id: 'in-raw', direction: 'INPUT', materialNodeId: 'raw', materialKind: 'RAW_MATERIAL', unit: 'kg', ordinal: 0 },
          { id: 'out-fg', direction: 'OUTPUT', materialNodeId: 'finished', materialKind: 'FINISHED_GOOD', unit: 'kg', ordinal: 0 },
        ],
      } },
      material('finished', 'FINISHED_GOOD', product, 520),
    ],
    edges: [
      { id: 'raw-cook', source: 'raw', sourceHandle: 'output', target: 'cook', targetHandle: 'in-raw' },
      { id: 'cook-fg', source: 'cook', sourceHandle: 'out-fg', target: 'finished', targetHandle: 'input' },
    ],
    viewport: { x: 0, y: 0, zoom: 1 },
  }, 'PUT');
  const bom = await api('/bom/recipes/ensure-draft', {
    productTypeId: product.id, workflowRevisionId: draft.revisionId,
  });
  await api(`/bom/recipes/${bom.id}/items`, {
    materialTypeId: packaging, standardQuantity: 1, unit: '个',
    materialCategory: 'PACKAGING', packagingRole: 'PRIMARY_CONTAINER', naturalQuantity: 1,
  });
  await api(workflow + '/publish', { lockVersion: draft.lockVersion });
  const planned = await api('/production-plans', {
    notes: run, clientRequestId: run + '-plan', productTypeId: product.id, plannedQuantity: 2, plannedDate: date,
    expectedCompletionDate: date, sourceType: 'MANUAL', planType: 'FROM_INVENTORY', skipProcessReporting: false,
  });
  const planId = planned.id;
  assert(planId && planned.planNumber, 'New production plan identity missing');
  const plan = `/production-plans/${encodeURIComponent(planId)}`;
  const productionBatch = await api(plan + '/create-batch', {});
  assert(productionBatch.id, 'New production batch identity missing');
  return { plan, planId, productTypeId: product.id, date };
}

export async function arrival(api, run) {
  const path = '/operations/customer-material-arrivals';
  const notice = await api(path, { reason: 'GIFT', remark: run });
  const approved = await api(path + '/' + notice.id + '/approve', { remark: run });
  assert(approved.status === 'OPEN' && approved.receiptCount === 0);
  return approved;
}

// Independent drafts keep an unclickable time popper from hiding a broken confirmation.
export async function draft(api, run, explicit = false) {
  const fixture = await production(api, run);
  const raw = { workflowPortId: 'in-raw', materialNodeId: 'raw', quantity: 3, unit: 'kg' };
  let inputs = { materialInputTotals: [{ ...raw, materialTypeId: 'RMT-F006-001' }] };
  if (explicit) {
    const batches = await api('/material-batches/status/AVAILABLE?size=200');
    const batch = (batches.content ?? batches).find(b => b.materialTypeId === 'RMT-F006-001' && b.warehouseId);
    inputs = { rawMaterialInputs: [{ ...raw, materialBatchId: batch.id }] };
  }
  await api(fixture.plan + '/process-sheet/row/draft', {
    clientRowId: run, idempotencyKey: run, processCode: 'xiuyou', processOrder: 1,
    processName: '气调包装', processDate: fixture.date, productTypeId: fixture.productTypeId,
    finished: true, inputQuantity: 3, inputUnit: 'kg', outputQuantity: 2, unit: 'kg', outputUnit: 'kg',
    materialNodeId: 'finished', workflowPortId: 'out-fg',
    ...inputs,
    laborSegments: [{ startTime: '00:01', endTime: '00:11', workerCount: 1 }],
  });
  return { ...fixture, draft: true };
}
