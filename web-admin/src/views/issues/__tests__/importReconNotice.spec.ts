import { flushPromises, mount, RouterLinkStub } from '@vue/test-utils';
import { expect, it, vi } from 'vitest';
import { readImportReconSummary, type ImportReconSummary } from '@/api/importRecon';
import ImportReconNotice from '../ImportReconNotice.vue';

vi.mock('@/api/importRecon', () => ({ readImportReconSummary: vi.fn() }));

it('shows the missing source and switches to a difference alert after reconciliation', async () => {
  const run: NonNullable<ImportReconSummary['run']> = {
    checkedDays: 0,
    differences: 0,
    omitted: 0,
    unchecked: [{ date: '2026-10-13', source: 'OUTPUT_BY_DAY', reason: 'MISSING_SOURCE', sourceName: 'Capacity' }],
  };
  vi.mocked(readImportReconSummary)
    .mockResolvedValueOnce({ success: true, message: '', data: {
      status: 'MISSING_SOURCE', openCount: 0, run, differences: [],
    } })
    .mockResolvedValueOnce({ success: true, message: '', data: {
      status: 'MEASURED', openCount: 1, run: { ...run, checkedDays: 1, differences: 1, unchecked: [] },
      differences: [{
        date: '2026-10-13', code: '24011', unit: 'KG', difference: -10, recorded: true,
        day: { file: 'RECORDED_PRODUCTION', sheets: [], lots: [], quantity: null },
        lot: { file: 'Capacity', sheets: ['2026-10-13'], lots: [], quantity: 10 },
      }],
    } });
  const view = mount(ImportReconNotice, {
    props: { factoryId: 'F_RECON', refreshKey: 0 },
    global: { stubs: { RouterLink: RouterLinkStub } },
  });
  await flushPromises();

  expect(view.get('[data-testid="import-recon-missing-source"]').text()).toBe('缺源表');
  expect(view.get('[role="status"]').text()).toContain('Capacity');
  expect(view.find('[role="status"] p').exists()).toBe(false);

  await view.setProps({ refreshKey: 1 });
  await flushPromises();

  expect(view.find('[data-testid="import-recon-missing-source"]').exists()).toBe(false);
  expect(view.get('[role="status"] p').text()).toBe('已有 1 条差异待核实');
  expect(view.getComponent(RouterLinkStub).props('to')).toEqual({ path: '/issues', query: { source: 'importRecon' } });
  view.unmount();
});
