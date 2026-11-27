import { afterEach, describe, expect, it, vi } from 'vitest';
import { flushPromises, mount } from '@vue/test-utils';
import { i18n, loadLocaleModule } from '@/i18n';
import { nuxtPilotStubs } from '@/components/compat/testStubs';
import type { WarehouseLayout } from '@/api/warehouseLayout';
import StorageLocations from './index.vue';

const mocks = vi.hoisted(() => ({
  load: vi.fn(),
  save: vi.fn(),
  recognize: vi.fn(),
}));

vi.mock('vue-router', () => ({ useRouter: () => ({ push: vi.fn() }) }));
vi.mock('@/store/modules/auth', () => ({
  useAuthStore: () => ({ factoryId: 'F1', currentRole: 'warehouse_manager' }),
}));
vi.mock('@/store/modules/permission', () => ({ usePermissionStore: () => ({}) }));
vi.mock('@/api/request', () => ({
  get: async () => ({ success: true, data: { content: [], totalElements: 0 } }),
  put: vi.fn(),
}));
vi.mock('@/api/factoryWarehouse', () => ({
  listWarehouses: async () => ({ success: true, data: [] }),
  WAREHOUSE_TYPE_LABELS: {},
}));
vi.mock('@/api/warehouseLayout', () => ({
  getWarehouseLayout: mocks.load,
  saveWarehouseLayout: mocks.save,
  recognizeWarehouseLayout: mocks.recognize,
}));

const layout: WarehouseLayout = {
  zones: [{ id: 'Z1', name: 'Chilled', prefix: 'CL', color: '#ffffff' }],
  locations: [],
  floors: [],
};

async function mountPage() {
  mocks.load.mockResolvedValue({ success: true, data: { ...layout, version: 6 } });
  mocks.save.mockImplementation(async (_factory, saved: WarehouseLayout, version: number) => ({
    success: true, data: { ...saved, version: version + 1 },
  }));
  const wrapper = mount(StorageLocations, {
    global: {
      stubs: { ...nuxtPilotStubs, VueFlow: true, WarehouseFloorOverlay: true, AiUploadHint: true },
    },
  });
  await flushPromises();
  await wrapper.get('[data-activity-action="storage.tab.map"]').trigger('click');
  return wrapper;
}

afterEach(() => {
  i18n.global.locale.value = 'zh-CN';
  vi.clearAllMocks();
});

describe('warehouse map in resource locales', () => {
  it.each([
    ['en-US', 'Add floor', 'Floor 1'],
    ['it-IT', 'Aggiungere un piano', 'Piano 1'],
  ] as const)('renders a localized floor while saving the canonical name in %s', async (locale, add, floor) => {
    await loadLocaleModule('warehouse');
    i18n.global.locale.value = locale;
    const wrapper = await mountPage();
    try {
      const addFloor = wrapper.findAll('button').find(button => button.text() === add);
      expect(addFloor).toBeDefined();
      await addFloor!.trigger('click');
      await flushPromises();
      expect(wrapper.text()).toContain(floor);
      expect(wrapper.text()).not.toMatch(/\p{Script=Han}/u);
      expect(mocks.save).toHaveBeenCalledExactlyOnceWith('F1', expect.objectContaining({
        floors: [expect.objectContaining({ name: '1 层' })],
      }), 6);
    } finally {
      wrapper.unmount();
    }
  });

  it.each(['base map', 'recognized layout'])('keeps the Chinese first-floor name when applying a %s in Italian', async (action) => {
    await loadLocaleModule('warehouse');
    i18n.global.locale.value = 'it-IT';
    mocks.recognize.mockResolvedValue({
      success: true,
      data: { zones: [{ name: 'Frozen', prefix: 'FR' }], racks: [], confidence: 1 },
    });
    const wrapper = await mountPage();
    try {
      const input = wrapper.get('input[type="file"]');
      Object.defineProperty(input.element, 'files', {
        configurable: true,
        value: [new File(['map'], 'map.png', { type: 'image/png' })],
      });
      await input.trigger('change');
      const label = action === 'base map' ? 'Salvare solo la pianta' : 'Applicare i risultati del riconoscimento';
      const findButton = () => wrapper.findAll('button').find(button => button.text() === label);
      await vi.waitFor(() => expect(findButton()).toBeDefined());
      await findButton()!.trigger('click');
      await flushPromises();
      expect(mocks.save).toHaveBeenCalledExactlyOnceWith('F1', expect.objectContaining({
        floors: [expect.objectContaining({ name: '1 层' })],
      }), 6);
      expect(wrapper.text()).toContain('Piano 1');
    } finally {
      wrapper.unmount();
    }
  });

  it('renders a localized rack while saving its canonical name in Italian', async () => {
    await loadLocaleModule('warehouse');
    i18n.global.locale.value = 'it-IT';
    const wrapper = await mountPage();
    try {
      const findButton = (label: string) => wrapper.findAll('button').find(button => button.text() === label);
      await findButton('Aggiungere un piano')!.trigger('click');
      await flushPromises();
      mocks.save.mockClear();
      await findButton('Aggiungere uno scaffale')!.trigger('click');
      await flushPromises();
      expect(wrapper.text()).toContain('Scaffalatura 1');
      expect(mocks.save).toHaveBeenCalledExactlyOnceWith('F1', expect.objectContaining({
        floors: [expect.objectContaining({ racks: [expect.objectContaining({ name: '1 号货架' })] })],
      }), 7);
    } finally {
      wrapper.unmount();
    }
  });
});
