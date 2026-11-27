import { flushPromises, mount } from '@vue/test-utils';
import { h } from 'vue';
import { expect, it, vi } from 'vitest';
import ReversalList from '../list.vue';
import WorkspaceRouteCache from '@/components/layout/WorkspaceRouteCache.vue';

const api = vi.hoisted(() => ({ get: vi.fn(), put: vi.fn() }));
vi.mock('@/api/request', () => api);
vi.mock('@/utils/errorToast', () => ({ handleCatchError: vi.fn() }));
vi.mock('@/i18n-pilot/useT', () => ({ useT: () => ({ t: (key: string) => key }) }));
vi.mock('vue-router', () => ({ useRouter: () => ({ push: vi.fn() }) }));
vi.mock('@/store/modules/auth', () => ({ useAuthStore: () => ({ factoryId: 'F001', user: { id: 7 } }) }));
vi.mock('@/store/modules/permission', () => ({ usePermissionStore: () => ({ canWrite: () => true }) }));

const ownRequest = { id: 42, batchId: 19, submittedBy: 7, status: 'PENDING' };

it('re-reads the cached list after a detail visit, with one request on first mount and none while away', async () => {
  const fetchReversals = vi.fn().mockResolvedValueOnce({ success: true, data: [ownRequest] })
    .mockResolvedValueOnce({ success: true, data: [ownRequest, { ...ownRequest, id: 43 }] });
  api.get.mockImplementation((path: string) => path === '/F001/reversals'
    ? fetchReversals() : Promise.resolve({ success: true, data: {} }));
  const keys = ['list', 'detail'];
  const wrapper = mount(WorkspaceRouteCache, {
    props: { component: h(ReversalList), activeKey: 'list', cacheKeys: keys },
    global: { stubs: {
      USelect: true, UButton: true, UModal: true, UAlert: true, UTextarea: true,
      UTable: { props: ['data'], template: '<div>{{ data.map(row => row.id).join(",") }}</div>' },
    } },
  });
  try {
    await flushPromises();
    expect(fetchReversals).toHaveBeenCalledTimes(1);
    expect(wrapper.text()).toContain('42');
    expect(wrapper.text()).not.toContain('43');
    await wrapper.setProps({ activeKey: 'detail', component: h('div', 'batch details') });
    await flushPromises();
    expect(fetchReversals).toHaveBeenCalledTimes(1);
    await wrapper.setProps({ activeKey: 'list', component: h(ReversalList) });
    await flushPromises();
    expect(fetchReversals).toHaveBeenCalledTimes(2);
    expect(wrapper.text()).toContain('42,43');
  } finally {
    wrapper.unmount();
  }
});

it.each([false, true])('keeps cancellation and honors allowSelfApproval=%s', async (allowSelfApproval) => {
  api.put.mockReset().mockResolvedValue({ success: true });
  api.get.mockImplementation(async (path: string) => {
    if (path === '/F001/settings/features') return { success: true, data: { allowSelfApproval } };
    if (path === '/F001/reversals') return { success: true, data: [ownRequest] };
    throw new Error('Unexpected path ' + path);
  });
  const wrapper = mount(ReversalList, {
    global: {
      stubs: {
        USelect: true,
        UAlert: true,
        UTextarea: true,
        UButton: { template: '<button><slot /></button>' },
        UTable: {
          props: ['data'],
          template: '<div v-for="row in data" :key="row.id"><slot name="actions-cell" :row="{ original: row }" /></div>',
        },
        UModal: {
          props: ['open'],
          template: '<div v-if="open"><slot name="body" /><slot name="footer" /></div>',
        },
        SelfApprovalReasonField: {
          emits: ['update:modelValue'],
          setup(_, { emit }) {
            return () => h('input', { onInput: () => emit('update:modelValue', '  Sole approver  ') });
          },
        },
      },
    },
  });

  try {
    await flushPromises();
    const button = (label: string) => wrapper.findAll('button').find(item => item.text() === label);
    expect(button('production.reversals.cancel')).toBeDefined();
    const approve = button('批准');
    expect(Boolean(approve)).toBe(allowSelfApproval);
    if (approve) {
      await approve.trigger('click');
      await wrapper.get('input').trigger('input');
      await button('确认批准')!.trigger('click');
      await flushPromises();
      expect(api.put).toHaveBeenCalledExactlyOnceWith('/F001/reversals/42/approve', {
        selfApprovalReason: 'Sole approver',
      });
    } else {
      expect(api.put).not.toHaveBeenCalled();
    }
  } finally {
    wrapper.unmount();
  }
});
