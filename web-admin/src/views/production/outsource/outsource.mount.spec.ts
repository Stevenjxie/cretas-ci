// @vitest-environment jsdom
import { flushPromises, mount } from '@vue/test-utils';
import { reactive } from 'vue';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { nuxtUiStubs } from '@/__tests__/helpers/nuxtUiStubs';
import OutsourceOrders from './index.vue';

const mocks = vi.hoisted(() => ({
  get: vi.fn(),
  download: vi.fn(),
  write: true,
}));

vi.mock('vue-router', () => ({ useRoute: () => ({ query: {} }), useRouter: () => ({ push: vi.fn() }) }));
vi.mock('@/store/modules/auth', () => ({ useAuthStore: () => ({ factoryId: 'F006', user: { id: 1 } }) }));
vi.mock('@/store/modules/permission', () => ({
  usePermissionStore: () => reactive({
    hasFullAccess: () => mocks.write,
    canWrite: () => mocks.write,
    canAccess: () => true,
  }),
}));
vi.mock('@/api/request', () => ({
  get: (path: string, config: object) => (
    path.endsWith('/export') ? mocks.download(path, config) : mocks.get(path, config)
  ),
}));

function mountPage() {
  return mount(OutsourceOrders, {
    global: {
      stubs: {
        ...nuxtUiStubs,
        CreateOutsourceDialog: { name: 'CreateOutsourceDialog', emits: ['created'], template: '<div data-testid="new-order-form" />' },
      },
    },
  });
}

describe('委外单列表操作', () => {
  beforeEach(() => {
    mocks.write = true;
    mocks.get.mockReset().mockResolvedValue({ success: true, data: { content: [], totalElements: 0 } });
    mocks.download.mockReset().mockResolvedValue({ success: true, data: new Blob() });
  });

  it('生产写权限可打开新建并在成功后展示详情、重新加载列表', async () => {
    const page = mountPage();
    try {
      await flushPromises();
      await page.findAll('button').find(button => button.text() === '新建委外单')!.trigger('click');
      expect(page.get('[data-testid="new-order-form"]').exists()).toBe(true);
      page.getComponent({ name: 'CreateOutsourceDialog' }).vm.$emit('created', {
        id: 'O1', orderNo: 'OS-TEST-01', status: 'DRAFT', lines: [], balances: [], movements: [],
      });
      await flushPromises();
      expect(page.find('[data-testid="new-order-form"]').exists()).toBe(false);
      expect(page.get('[data-testid="outsource-detail-summary"]').text()).toContain('草稿');
      expect(mocks.get.mock.calls.filter(([path]) => path === '/F006/outsource-orders')).toHaveLength(2);
    } finally {
      page.unmount();
    }
  });

  it('生产只读权限隐藏新建，下载使用已查询筛选且不带分页', async () => {
    mocks.write = false;
    const createObjectUrl = vi.spyOn(URL, 'createObjectURL').mockReturnValue('blob:orders');
    const revokeObjectUrl = vi.spyOn(URL, 'revokeObjectURL').mockImplementation(() => {});
    const click = vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(() => {});
    const page = mountPage();
    try {
      await flushPromises();
      expect(page.findAll('button').map(button => button.text())).not.toContain('新建委外单');
      const keyword = page.get('[data-testid="outsource-keyword"]');
      await keyword.setValue(' OS-TEST ');
      await keyword.trigger('keyup.enter');
      await flushPromises();
      await keyword.setValue('未点击搜索');
      await page.findAll('button').find(button => button.text() === '导出筛选结果')!.trigger('click');
      await flushPromises();
      expect(mocks.download).toHaveBeenCalledExactlyOnceWith('/F006/outsource-orders/export', {
        params: { keyword: 'OS-TEST', status: 'DRAFT,RELEASED' },
        responseType: 'blob', _silent: true,
      });
      expect(click.mock.instances[0]).toHaveProperty('download', 'outsource-orders.xlsx');
      await vi.waitFor(() => expect(revokeObjectUrl).toHaveBeenCalledWith('blob:orders'));
    } finally {
      page.unmount();
      createObjectUrl.mockRestore();
      revokeObjectUrl.mockRestore();
      click.mockRestore();
    }
  });
});
