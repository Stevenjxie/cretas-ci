import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { describe, expect, it } from 'vitest';

const source = readFileSync(resolve(__dirname, '../detail.vue'), 'utf8');

describe('sales delivery logistics company choices', () => {
  it('offers a selectable carrier and an explicit custom-company path in both delivery dialogs', () => {
    expect(source).toContain("const LOGISTICS_COMPANY_ITEMS = [");
    expect(source).toContain("t('sales.orderDelivery.logisticsSf')");
    expect(source).toContain("t('sales.orderDelivery.otherCompany')");
    expect(source).toContain("v-model=\"deliveryForm.logisticsCompany\"");
    expect(source).toContain("v-model=\"shipmentForm.logisticsCompany\"");
    expect(source).toContain("deliveryForm.logisticsCompany === 'OTHER'");
    expect(source).toContain("shipmentForm.logisticsCompany === 'OTHER'");
  });

  it('sends the entered custom company instead of the sentinel value', () => {
    expect(source).toContain("const logisticsCompany = deliveryForm.value.logisticsCompany === 'OTHER'");
    expect(source).toContain("const logisticsCompany = shipmentForm.value.logisticsCompany === 'OTHER'");
    expect(source).toContain("logisticsCompany,");
  });

  it('clears stale carrier metadata when switching away from logistics', () => {
    expect(source).toContain("watch(() => deliveryForm.value.deliveryMethod");
    expect(source).toContain("watch(() => shipmentForm.value.deliveryMethod");
    expect(source).toContain("deliveryForm.value.trackingNumber = ''");
    expect(source).toContain("shipmentForm.value.trackingNumber = ''");
  });
});
