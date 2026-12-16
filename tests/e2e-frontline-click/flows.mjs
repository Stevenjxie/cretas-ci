import assert from 'node:assert/strict';
import { production, arrival, draft } from './fixtures.mjs';

async function fill(input, value) {
  await input.fill(String(value));
  await input.blur();
}

async function submit(page, path, button) {
  const [response] = await Promise.all([
    page.waitForResponse(r => r.url().endsWith('/F006' + path) && ['PUT', 'POST'].includes(r.request().method()), { timeout: 15000 }),
    button.click(),
  ]);
  const json = await response.json();
  assert(response.ok() && json.success === true, 'submit failed ' + response.status());
  return json.data;
}

async function datePicker(page, scope) {
  const input = scope.locator('.el-date-editor input');
  await input.click();
  const today = page.locator('.el-date-table:visible td.today .el-date-table-cell');
  await today.click();
  const date = new Intl.DateTimeFormat('sv-SE', { timeZone: 'Asia/Shanghai' }).format(new Date());
  assert.equal(await input.inputValue(), date);
  await today.waitFor({ state: 'hidden' });
  return date;
}

async function choose(page, select, label) {
  await select.click();
  const options = page.locator('.el-select-dropdown__item:visible:not(.is-disabled)');
  const option = label ? options.filter({ hasText: label }) : page.locator('.el-select-dropdown__item:visible:not(.is-disabled):not(.is-selected)').first();
  const text = (await option.innerText()).trim();
  assert(text);
  await option.click();
  await option.waitFor({ state: 'hidden' });
  assert((await select.innerText()).includes(text), 'selection not applied');
}

async function time(page, sheet, field, offset) {
  const input = sheet.getByTestId(field).locator('input');
  await input.click();
  const panel = page.locator('.el-time-panel:visible');
  const spinner = panel.locator('.el-time-spinner__list').nth(1);
  const current = Number(await spinner.locator('.is-active').innerText());
  const minute = String(Math.min(59, Math.max(0, current + offset))).padStart(2, '0');
  await spinner.getByText(minute, { exact: true }).click();
  await panel.locator('.el-time-panel__btn.confirm').click();
  assert.equal((await input.inputValue()).slice(-2), minute);
}

async function openSheet(page, planId, existing = false) {
  await page.goto('/production/plans?openProcessEntryPlan=' + encodeURIComponent(planId));
  const sheet = page.getByRole('dialog').getByTestId('process-report-1');
  await sheet.waitFor();
  if (!existing) await sheet.getByTestId('add-process-row').click();
  return sheet;
}

export async function report({ page, api, fixture, shot }) {
  const { plan, planId } = fixture;
  const sheet = await openSheet(page, planId, fixture.draft);
  if (!fixture.draft) {
    await fill(sheet.getByTestId('material-input-total').locator('input:not([type=checkbox])'), 3);
    await fill(sheet.getByTestId('output-quantity').locator('input'), 2);
    await fill(sheet.getByTestId('output-worker-count').locator('input'), 1);
    await time(page, sheet, 'output-start-time', -2);
    await time(page, sheet, 'output-end-time', 1);
  }
  await sheet.getByTestId('process-report-submit').click();
  const confirm = page.locator('.el-message-box:visible').filter({ hasText: '确认正式报工' });
  await confirm.waitFor();
  await shot('formal-confirm');
  const saved = await submit(page, plan + '/process-sheet/row/submit', confirm.locator('button.el-button--primary'));
  assert(saved.batchNumber);
  const code = await sheet.getAttribute('data-process-code');
  const rows = await api(plan + '/process-sheet/rows?process=' + encodeURIComponent(code) + '&processOrder=1');
  assert(rows.some(row => row.batchNumber === saved.batchNumber && row.materialized === true &&
    row.submissionStatus === 'SUBMITTED' && Number(row.payload.outputQuantity) === 2), 'formal report not persisted');
}

export async function pickers({ page, fixture }) {
  const sheet = await openSheet(page, fixture.planId);
  await datePicker(page, sheet.getByTestId('production-date'));
}

export async function receive({ page, api, fixture, shot }) {
  await page.goto('/warehouse/materials?view=TASKS&arrivalNoticeId=' + fixture.id);
  const row = page.locator('tr.el-table__row').filter({ hasText: fixture.noticeNumber });
  await row.locator('button').first().click();
  const dialog = page.locator('.el-dialog:visible').filter({ hasText: fixture.noticeNumber });
  await choose(page, dialog.locator('.el-select').nth(0), 'STAGE-RM');
  await choose(page, dialog.locator('.el-select').nth(1), 'WH-LOG');
  await fill(dialog.locator('.el-input-number input').first(), 5);
  for (const picker of await dialog.locator('.el-date-editor').all()) {
    await datePicker(page, picker.locator('..'));
  }
  assert.equal(await dialog.locator('.el-date-editor').count(), 2);
  await shot('receipt');
  await dialog.locator('button.el-button--success').click();
  await submit(page, '/warehouse/receiving/arrival-notices/' + fixture.id + '/receipts',
    page.locator('.el-message-box:visible button.el-button--primary'));
  const notices = await api('/operations/customer-material-arrivals?openOnly=false');
  assert(notices.some(n => n.id === fixture.id && n.status === 'RECEIVED' && n.receiptCount === 1),
    'receipt not persisted');
}

export async function issue({ page, api, fixture, shot }) {
  const path = '/material-requisitions/' + fixture.id;
  await page.goto('/warehouse/material-requisitions');
  await page.getByTestId('material-requisition-confirm-' + fixture.id).click();
  const dialog = page.getByRole('dialog');
  const item = fixture.items.find(i => i.materialTypeId === 'RMT-F006-001');
  await fill(dialog.getByTestId('picked-input-' + item.id).locator('input'), 3);
  const pack = fixture.items.find(i => i.materialTypeId === 'RMT-F006-TEST-003');
  await fill(dialog.getByTestId('picked-input-' + pack.id).locator('input'), 2);
  await shot('pick');
  await submit(page, path + '/confirm-picking', dialog.getByTestId('material-requisition-submit'));
  const result = await api(path);
  assert(result.items.some(i => i.id === item.id && Number(i.pickedQty) === 3), 'picked quantity not persisted');
  await page.getByTestId('material-requisition-transfer-' + fixture.id).click();
  await submit(page, path + '/transfer', page.getByRole('button', { name: '确认调拨', exact: true }));
  const transfer = await api(path);
  // The warehouse allocates FEFO on transfer. New requisitions intentionally have no outboundTransferId.
  assert(transfer.status === 'TRANSFERRED' && transfer.transferredAt, 'outbound transfer not persisted');
  const batches = transfer.items.find(i => i.id === item.id).batchNumbers;
  assert(batches.every(b => b.batchId && b.workshopBatchId && Number(b.qty) > 0));
  assert.equal(batches.reduce((sum, b) => sum + Number(b.qty), 0), 3);
  await page.getByTestId('material-requisition-receive-' + fixture.id).click();
  await submit(page, path + '/receive', page.getByRole('button', { name: '确认签收', exact: true }));
  assert.equal((await api(path)).status, 'ISSUED');
}

export const cases = [
  ['pickers', production, pickers],
  ['batch', (api, run) => draft(api, run, true), async ({ page, fixture }) => {
    const sheet = await openSheet(page, fixture.planId, true);
    await choose(page, sheet.getByTestId('legacy-raw-batch-picker'));
  }],
  ['report', production, report],
  ['formal-confirm', draft, report],
  ['receive', arrival, receive],
  ['issue', async (api, run) => {
    const { planId } = await production(api, run);
    const warehouseId = '3523a235-f063-473c-ad1d-9725ace63752';
    await api('/material-batches/opening', { batchKey: run + '-out', items: [
      { materialTypeId: 'RMT-F006-001', warehouseId, quantity: 3, quantityUnit: 'kg', unitPrice: 12 },
      { materialTypeId: 'RMT-F006-TEST-003', warehouseId, quantity: 2, quantityUnit: '个', unitPrice: 2 },
    ] });
    const req = await api('/material-requisitions/generate', { productionPlanId: planId, plannedRawInputKg: 3 });
    await api('/material-requisitions/' + req.id + '/start-picking', {}, 'PUT');
    return req;
  }, issue],
];
