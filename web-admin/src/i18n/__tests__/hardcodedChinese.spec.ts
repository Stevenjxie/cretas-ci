import { describe, expect, it } from 'vitest';
import { addedVisibleChinese, checksSource } from '../../../scripts/check-hardcoded-chinese.mjs';

describe('new Chinese UI copy gate', () => {
  it('blocks added template, script popup, accessibility and dynamic display text', () => {
    const source = [
      '<template><div><button>新增记录</button><input placeholder="填写名称" />',
      '<div :aria-label="valid ? \'通过\' : \'驳回\'">{{ statusText }}</div></div></template>',
      '<script setup lang="ts">',
      'const statusText = computed(() => `状态：${row.status}`);',
      'ElMessage.warning(`未找到：${row.name}`);',
      'ElMessageBox.confirm("是否继续", "确认操作");',
      '</script>',
    ].join('\n');
    const issues = addedVisibleChinese('', source, 'web-admin/src/views/test.vue');
    expect(issues.map(issue => issue.text)).toEqual([
      '新增记录', '填写名称', '通过', '驳回', '未找到：', '是否继续', '确认操作', '状态：',
    ]);
    expect(issues.every(issue => issue.line > 0)).toBe(true);
  });

  it('passes historical text, translated copy, runtime names, data comparisons and logs', () => {
    const baseline = '<template><span>历史文案</span></template>';
    const source = [
      '<template><div><span>历史文案</span><span>{{ row.productName }}</span>',
      '<span>{{ row.status === "已完成" ? t("status.done") : row.name }}</span>',
      '<input :placeholder="t(\'common.search\')" /></div></template>',
      '<script setup lang="ts">',
      'console.debug("内部记录");',
      'const filters = { productName: "蓝莓酸奶" };',
      '</script>',
    ].join('\n');
    expect(addedVisibleChinese(baseline, source, 'web-admin/src/views/test.vue')).toEqual([]);
    expect(checksSource('web-admin/src/locales/zh-CN/example.json')).toBe(false);
    expect(checksSource('web-admin/src/views/__tests__/fixture.spec.ts')).toBe(false);
    expect(addedVisibleChinese(baseline, baseline.replace('</template>', '<span>历史文案</span></template>'), 'view.vue'))
      .toHaveLength(1);
  });

  it('blocks new labels in a status map displayed through a template lookup', () => {
    const baseline = `
      <template><span>{{ statusLabels[comparison.status] }}</span></template>
      <script setup lang="ts">
      const statusLabels = { NOT_COMPARABLE: '不可比较', OK: '已核验' } as const;
      </script>`;
    const source = baseline.replace("'不可比较'", "'当前记录暂不可比较'");
    expect(addedVisibleChinese(baseline, source, 'status.vue').map(issue => issue.text))
      .toEqual(['当前记录暂不可比较']);
  });

  it('reports a top-level let map only when its label is displayed', () => {
    const source = `
      <template><span>{{ labels[state] }}</span></template>
      <script setup lang="ts">
      let labels = { OK: '已完成' };
      const state = 'OK';
      </script>`;
    const unused = source.replace('{{ labels[state] }}', '{{ state }}');
    expect(addedVisibleChinese('', source, 'status.vue').map(issue => issue.text)).toEqual(['已完成']);
    expect(addedVisibleChinese('', unused, 'status.vue')).toEqual([]);
  });

  it('blocks visible Vue h children while preserving existing render copy and runtime data', () => {
    const baseline = `
      import { h, h as vnode } from 'vue';
      const attributes = { id: '内部属性' };
      export const render = () => h('div', [h('span', '历史提示')]);
    `;
    const source = baseline.replace("h('span', '历史提示')", `
      h('span', '历史提示'),
      h('span', '保存成功'),
      vnode('span', { id: '内部标记' }, ['已保存']),
      h('span', row.productName),
      h('span', attributes),
      h('span', { id: '内部编号' })
    `);
    expect(addedVisibleChinese(baseline, source, 'render.ts').map(issue => issue.text))
      .toEqual(['保存成功', '已保存']);
  });

  it('ignores selector keys, unused map entries, and runtime member lookups', () => {
    const source = `
      <template><div>{{ statusLabels['已审'] }} {{ row.productName }} {{ row['业务名'] }}</div></template>
      <script setup lang="ts">
      const statusLabels = { '已审': 'Reviewed', '待审': '未显示的标签' } satisfies Record<string, string>;
      const row = await loadProduct();
      </script>`;
    expect(addedVisibleChinese('', source, 'status.vue')).toEqual([]);
  });

  it('blocks text constants passed as two-argument Vue h children', () => {
    const baseline = `
      import { h as vnode } from 'vue';
      const copy = ('保存成功' as const);
      const alias = copy + '。';
      export const render = () => [vnode('span', copy), vnode('span', alias)];
    `;
    expect(addedVisibleChinese('', baseline, 'render.ts').map(issue => issue.text)).toEqual(['保存成功', '保存成功。']);
    expect(addedVisibleChinese(baseline, baseline + '// unrelated edit', 'render.ts')).toEqual([]);
  });

  it('reports only the statically displayed dot-notation label', () => {
    const baseline = `
      <template><span>{{ labels.OK }} {{ row.productName }}</span></template>
      <script setup lang="ts">
      const labels = { OK: '已完成', unused: '未显示' } as const;
      const row = await loadProduct();
      </script>`;
    const changed = baseline.replace('已完成', '审核已完成').replace('未显示', '内部标签');
    expect(addedVisibleChinese(baseline, changed, 'status.vue').map(issue => issue.text)).toEqual(['审核已完成']);
  });

  it('allows a v-for row that shadows a top-level map and still checks labels outside the loop', () => {
    const source = `
      <template>
        <div v-for="row in rows" :key="row.id"><span>{{ row.productName }}</span></div>
      </template>
      <script setup lang="ts">
      const row = { productName: '内部样品' };
      const labels = { OK: '已完成' };
      const rows = await loadProducts();
      console.debug(row);
      </script>`;
    const displayed = source.replace('</template>', '<span>{{ labels.OK }}</span></template>');
    expect(addedVisibleChinese('', source, 'products.vue')).toEqual([]);
    expect(addedVisibleChinese('', displayed, 'products.vue').map(issue => issue.text)).toEqual(['已完成']);
  });

  it.each([
    ['object shorthand', '({ row })'],
    ['array item after a hole', '([, row])'],
    ['renamed nested binding with defaults', '({ entry: { current: row = makeRow(1, 2) } = fallback })'],
    ['array rest', '([first, ...row])'],
    ['value in a tuple', '(row, key, index)'],
    ['key in a tuple', '(item, row)'],
    ['index in a tuple', '({ item }, key, row)'],
  ])('resolves the v-for %s only inside its loop', (_, alias) => {
    const source = `
      <template>
        <div v-for="${alias} in rows" :title="row.productName">
          <span v-for="child in children">{{ row.productName }}</span>
        </div>
      </template>
      <script setup lang="ts">
      const row = { productName: '内部样品', OK: '已完成' };
      const rows = await loadProducts();
      </script>`;
    const displayed = source.replace('</template>', '<span>{{ row.OK }}</span></template>');
    expect(addedVisibleChinese('', source, 'products.vue')).toEqual([]);
    expect(addedVisibleChinese('', displayed, 'products.vue').map(issue => issue.text)).toEqual(['已完成']);
  });

  it('keeps property names and default references visible within the loop', () => {
    const source = `
      <template>
        <div v-for="({ status: row = fallback }) in rows">
          {{ row.productName }} {{ status.OK }} {{ fallback.OK }}
        </div>
      </template>
      <script setup lang="ts">
      const row = { productName: '内部样品' };
      const status = { OK: '已完成' };
      const fallback = { OK: '默认状态' };
      </script>`;
    expect(addedVisibleChinese('', source, 'products.vue').map(issue => issue.text)).toEqual(['已完成', '默认状态']);
  });

  it('allows ordinary h calls, including a local parameter shadowing the Vue import', () => {
    const ordinary = `
      const h = (prefix, key) => prefix + key;
      export const cacheKey = h('unit:', '内部键');
    `;
    const shadowed = `
      import { h } from 'vue';
      export const view = () => h('span', '界面文案');
      export const cacheKey = (h) => h('unit:', '内部键');
    `;
    const external = `
      import { h } from './cache-keys';
      export const cacheKey = h('unit:', '内部键');
    `;
    expect(addedVisibleChinese('', ordinary, 'key.ts')).toEqual([]);
    expect(addedVisibleChinese('', external, 'key.ts')).toEqual([]);
    expect(addedVisibleChinese('', shadowed, 'render.ts').map(issue => issue.text)).toEqual(['界面文案']);
  });

  it('allows h props referenced by a variable and runtime text, including a shadowed constant', () => {
    const source = `
      import { h } from 'vue';
      const props = { id: '内部编号' };
      const copy = '仅用于日志';
      console.debug(copy);
      export const render = (copy, row) => [
        h('span', copy),
        h('span', props),
        h('span', row.productName),
      ];
    `;
    expect(addedVisibleChinese('', source, 'render.ts')).toEqual([]);
  });
});
