/**
 * #2051 的 41 个 en/it quality 键必须真有读者：过程抽检记录页切到 it-IT / en-US 时读到对应语言，
 * 而且是真实 i18n 实例 + 真实 useT（桥关掉 = useT 只读 zh-CN 时，这些断言必须变红）。
 */
import { flushPromises, mount } from '@vue/test-utils';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { ProcessCheckRow } from '@/api/processChecks';
import { nuxtUiStubs } from '@/__tests__/helpers/nuxtUiStubs';
import { loadLocaleModule } from '@/i18n';
import { setExplicitLocale, setLocaleContext } from '@/i18n/preferences';
import { pseudoLocale, pseudoMarkers } from '@/i18n/pseudoLocale';
import Page from './index.vue';

const get = vi.hoisted(() => vi.fn());
vi.mock('@/api/request', () => ({ get }));
vi.mock('@/store/modules/auth', () => ({ useAuthStore: () => ({ factoryId: 'IT-PROCESS-QC' }) }));

const row = {
  id: 81, checkedAt: '2026-11-22T09:30:00', batchNumber: null, productTypeId: 'P2', productName: '包子',
  stageName: '抽样称重', type: 'WEIGHT_CHECK', typeName: '称重检测', operatorName: null,
  inputWeight: null, outputWeight: 0, passCount: 3, failCount: null, productTemperature: null, notes: null,
} satisfies ProcessCheckRow;
const result = {
  records: { content: [row], totalElements: 1, totalPages: 1 },
  typeCounts: [{ type: 'WEIGHT_CHECK', typeName: '称重检测', count: 1 }],
};

function mountPage() {
  return mount(Page, { global: { stubs: {
    ...nuxtUiStubs,
    UCard: { template: '<article><slot /></article>' },
    UFormField: { props: ['label'], template: '<label>{{ label }}<slot /></label>' },
    USelect: {
      props: ['items', 'modelValue'],
      template: '<span>{{ items.find(item => item.value === modelValue)?.label }}</span>',
    },
    USelectMenu: {
      props: ['items', 'modelValue', 'searchInput'],
      template: '<span>{{ items.find(item => item.value === modelValue)?.label }}<input :placeholder="searchInput.placeholder" /></span>',
    },
    UTable: {
      props: ['data', 'columns', 'loading'],
      template: `<table><thead><tr><th v-for="column in columns" :key="column.id">{{ column.header }}</th></tr></thead><tbody>
        <tr v-for="r in data" :key="r.id"><td v-for="column in columns" :key="column.id">
          <slot :name="column.id + '-cell'" :row="{ original: r }">{{ column.accessorFn?.(r) }}</slot>
        </td></tr>
        <tr v-if="!data.length"><td><slot name="empty" /></td></tr>
      </tbody></table>`,
    },
  } } });
}

beforeEach(() => {
  get.mockReset();
  get.mockImplementation((url: string) => Promise.resolve({
    success: true,
    data: url.endsWith('/quality/process-checks') ? result : { content: [{ id: 'P2', name: '包子' }] },
  }));
});

afterEach(() => {
  localStorage.clear();
  setLocaleContext();
});

describe('过程抽检记录页随界面语言显示', () => {
  it('伪语言标记页面全部可见词条，保留业务数据并把标题拉长约三分之一', async () => {
    await loadLocaleModule('quality');
    setExplicitLocale(pseudoLocale);
    const page = mountPage();
    try {
      await flushPromises();
      const title = page.get('h1').text();
      const padding = Array.from(title).filter(char => char === '～').length;
      expect(title).toContain('过程抽检记录');
      expect(padding / '过程抽检记录'.length).toBeGreaterThanOrEqual(0.30);
      expect(padding / '过程抽检记录'.length).toBeLessThanOrEqual(0.40);
      const texts: string[] = [];
      const walker = document.createTreeWalker(page.element, NodeFilter.SHOW_TEXT);
      for (let node = walker.nextNode(); node; node = walker.nextNode()) {
        const text = node.textContent?.trim();
        if (text && /\p{L}/u.test(text)) texts.push(text);
      }
      for (const attribute of ['placeholder', 'aria-label', 'title']) {
        texts.push(...page.findAll('[' + attribute + ']').map(element => element.attributes(attribute)));
      }
      const businessData = ['包子', '抽样称重'];
      const untranslated = texts.filter(text => !businessData.includes(text) &&
        !(text.startsWith(pseudoMarkers.start) && text.endsWith(pseudoMarkers.end)));
      expect(untranslated).toEqual([]);
      expect(texts.filter(text => text.startsWith(pseudoMarkers.start)).length).toBeGreaterThan(15);
      expect(texts).toEqual(expect.arrayContaining(businessData));
    } finally {
      page.unmount();
    }
  });

  it('zh-CN 为基线；切 it-IT / en-US 后标题、表头、汇总类型、空值和读数文案都换语言', async () => {
    await loadLocaleModule('quality');
    const page = mountPage();
    await flushPromises();
    expect(page.get('h1').text()).toBe('过程抽检记录');
    expect(page.findAll('th').map(cell => cell.text())[1]).toBe('批次号');

    setExplicitLocale('it-IT');
    await flushPromises();
    expect(page.get('h1').text()).toBe('Registro controlli di processo');
    expect(page.findAll('th').map(cell => cell.text()).slice(0, 2)).toEqual(['Data e ora controllo', 'Numero lotto']);
    expect(page.findAll('article').map(card => card.text())[0]).toContain('Controllo peso');
    expect(page.text()).not.toMatch(/[一-鿿]{2}.*批次号/);

    setExplicitLocale('en-US');
    await flushPromises();
    expect(page.get('h1').text()).toBe('Process check records');
    expect(page.findAll('th').map(cell => cell.text()).slice(0, 2)).toEqual(['Checked at', 'Batch number']);
    expect(page.findAll('article').map(card => card.text())[0]).toContain('Weight check');

    setExplicitLocale();
    await flushPromises();
    expect(page.get('h1').text()).toBe('过程抽检记录');
    page.unmount();
  });
});
