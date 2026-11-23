import assert from 'node:assert/strict';
import { test } from 'node:test';
import { visualPostFixture } from './visual-fixtures.mjs';

test('视觉 mock 固定响应只匹配 LSMDEMO 指定 POST，业务操作不匹配', () => {
  for (const endpoint of ['activity-events', 'client-errors', 'attachments/batch-3chip-counts', 'list-summary/purchaseOrder', 'list-summary/salesOrder', 'list-summary/returnOrder', 'list-summary/productionPlan']) {
    const path = '/api/mobile/LSMDEMO/' + endpoint;
    const fixture = visualPostFixture('POST', path);
    assert.equal(fixture?.success, true, endpoint);
    assert.deepEqual(fixture, visualPostFixture('POST', path));
    assert.equal(visualPostFixture('GET', path), undefined);
    assert.equal(visualPostFixture('POST', path.replace('LSMDEMO', 'F006')), undefined);
  }
  for (const endpoint of ['sales/orders', 'list-summary/salesOrder/approve', 'attachments', 'purchase/orders/create', 'list-summary/unknown']) {
    assert.equal(visualPostFixture('POST', '/api/mobile/LSMDEMO/' + endpoint), undefined, endpoint);
  }
});
