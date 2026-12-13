import { mount } from '@vue/test-utils';
import ElementPlus from 'element-plus';
import { afterEach, expect, it } from 'vitest';
import { i18n, loadLocaleModule } from '@/i18n';
import AttachmentUploadButton from '@/components/attachment/AttachmentUploadButton.vue';
import PotTracePanel from '@/components/pot/PotTracePanel.vue';

const initialLocale = i18n.global.locale.value;
afterEach(() => { i18n.global.locale.value = initialLocale; });

it.each([
  ['en-US', 'Add attachment', 'Trace by run', 'No runs recorded in this chain. Recalls cover the entire batch.'],
  ['it-IT', 'Aggiungi allegato', 'Tracciabilità per cottura', 'Nessuna cottura registrata in questa catena. Il richiamo riguarda l’intero lotto.'],
])('renders production detail controls in %s', async (locale, add, heading, empty) => {
  await loadLocaleModule('traceability');
  i18n.global.locale.value = locale;
  const global = { plugins: [ElementPlus] };
  const upload = mount(AttachmentUploadButton, {
    global, props: { entityType: 'PRODUCTION_BATCH', entityId: '42' },
  });
  expect.soft(upload.get('button').text()).toBe(add);
  await upload.setProps({ buttonLabel: 'PDF' });
  expect(upload.get('button').text()).toBe('PDF');
  upload.unmount();

  const panel = mount(PotTracePanel, {
    global, props: { factoryId: 'F006', rootProductionBatchId: null, nodes: [] },
  });
  expect.soft(panel.get('.card-title').text()).toBe(heading);
  expect.soft(panel.get('[data-testid="pot-trace-empty"]').text()).toBe(empty);
  panel.unmount();
});
