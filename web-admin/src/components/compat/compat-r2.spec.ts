import { defineComponent, h, nextTick, type Component } from 'vue';
import { flushPromises, mount } from '@vue/test-utils';
import { expect, it } from 'vitest';
import { i18n } from '@/i18n';
import { explicitLocale, setExplicitLocale } from '@/i18n/preferences';
import * as compat from './index';

const Icon = defineComponent(() => () => h('svg', { 'aria-label': '图标' }));
const surface = (template: string, props: string[] = [], emits: string[] = []) => ({ template, props, emits });
const input = surface('<input :type="type" :value="modelValue" @input="$emit(\'update:modelValue\', $event.target.value)" /><slot name="leading"/><slot name="trailing"/>',
  ['type', 'modelValue'], ['update:modelValue']);
const button = surface('<button :type="type" :disabled="disabled" @click="$emit(\'click\', $event)"><slot name="leading"/><slot/></button>',
  ['type', 'disabled', 'icon', 'color', 'variant'], ['click']);
const options = (slot: string, items = 'items') => '<div><div v-for="(item, index) in ' + items + '" :key="index"><slot name="' + slot + '" :item="item" :index="index" /></div></div>';
const globals = { stubs: {
  URadioGroup: true, UInput: input, UTextarea: surface('<textarea :value="modelValue" :rows="rows"/>', ['modelValue', 'rows', 'size']),
  UInputNumber: surface('<input :value="modelValue" />', ['modelValue', 'min', 'max', 'formatOptions', 'increment', 'orientation'], ['update:modelValue']),
  UButton: button, UIcon: surface('<i :data-icon="name" />', ['name']),
  UBadge: surface('<div><slot /></div>', ['color', 'variant', 'size']),
  UAlert: surface('<div><slot name="title"/><slot name="description"/></div>', ['icon', 'close', 'color', 'variant'], ['close']),
  UTooltip: surface('<div><slot/><slot name="content"/></div>', ['text', 'content', 'disabled']),
  UPopover: surface('<div><slot/><slot name="content"/></div>', ['mode','content','open'], ['update:open']),
  USlideover: surface('<div v-if="open"><slot name="title"/><slot name="body"/><slot name="footer"/></div>', ['open','side'], ['update:open','after:enter','after:leave']),
  USwitch: surface('<button @click="$emit(\'update:modelValue\', !modelValue)"><slot name="label"/></button>', ['modelValue','disabled'], ['update:modelValue']),
  UTimeline: surface(options('description'), ['items']),
  USelect: surface('<button />', ['items', 'modelValue'], ['update:modelValue']),
  UProgress: surface('<div />', ['modelValue', 'color']),
  UCheckbox: surface('<label><input type="checkbox" :checked="modelValue" :disabled="disabled" @change="$emit(\'update:modelValue\', $event.target.checked)"/><slot name="label">{{ label }}</slot></label>', ['label','modelValue','disabled'], ['update:modelValue']),
  ULink: surface('<a :href="to"><slot/></a>', ['to','disabled','replace']),
  UEmpty: surface('<div><slot name="leading"/><slot name="title"/><slot name="description"/><slot name="actions"/></div>', ['title','description','icon']),
  USeparator: surface('<div><slot/></div>', ['orientation','ui']),
  UTabs: surface(options('default') + options('content'), ['items','modelValue','orientation'], ['update:modelValue']),
  UAccordion: surface(options('default') + options('body'), ['items','modelValue','type'], ['update:modelValue']),
  UStepper: surface(options('indicator') + options('title') + options('description'), ['items','modelValue','orientation']),
  UDropdownMenu: surface('<div><slot/></div>' + options('item-label', 'items.flat()'), ['items','open','content'], ['update:open']),
  USelectMenu: surface(options('item-label', 'items.flat()') + '<slot name="empty"/>', ['items','modelValue'], ['update:modelValue']),
} };
const mountCompat = (component: Component, options: Parameters<typeof mount>[1] = {}) =>
  mount(component, { global: globals, ...options });

it('兼容组件在已挂载时随语言切换更新默认文案', async () => {
  const previousLocale = explicitLocale.value;
  setExplicitLocale('zh-CN');
  try {
    const wrapper = mount(defineComponent(() => () => h('main', [
      h(compat.CompatBreadcrumb),
      h(compat.CompatInput, { modelValue: 'text', clearable: true, showPassword: true }),
      h(compat.CompatInput, { modelValue: 'text', type: 'textarea', clearable: true }),
      h(compat.CompatInputNumber, { modelValue: 1, clearable: true }),
      h(compat.CompatPageHeader),
      h(compat.CompatSelect, { loading: true }),
      h(compat.CompatTag, { closable: true }),
      h(compat.CompatTimeSelect, { modelValue: '09:00' }),
    ])), { global: { ...globals, plugins: [i18n] } });

    const labels = () => wrapper.findAll('[aria-label]').map(node => node.attributes('aria-label'));
    expect(labels()).toEqual(['面包屑', '显示密码', '清空', '清空', '清空', '关闭', '清除时间']);
    expect(wrapper.get('header button').text()).toBe('返回');
    expect(wrapper.getComponent(compat.CompatSelect).text()).toBe('加载中');
    await wrapper.get('[aria-label="显示密码"]').trigger('click');
    expect(wrapper.get('[aria-label="隐藏密码"]').exists()).toBe(true);

    setExplicitLocale('it-IT');
    await nextTick();
    expect(labels()).toEqual([
      'Percorso di navigazione', 'Nascondi password', 'Svuota', 'Svuota', 'Svuota', 'Chiudi', 'Cancella orario',
    ]);
    expect(wrapper.get('header button').text()).toBe('Indietro');
    expect(wrapper.getComponent(compat.CompatSelect).text()).toBe('Caricamento');
    await wrapper.get('[aria-label="Nascondi password"]').trigger('click');
    expect(wrapper.get('[aria-label="Mostra password"]').exists()).toBe(true);
  } finally {
    setExplicitLocale(previousLocale);
  }
});

it('输入框保留数值展示、图标、更新、清除及密码切换', async () => {
  const wrapper = mountCompat(compat.CompatInput, { props: { modelValue: '密文', showPassword: true, clearable: true, prefixIcon: Icon } });
  expect(wrapper.get('input').attributes('type')).toBe('password');
  expect(wrapper.get('svg').attributes('aria-label')).toBe('图标');
  await wrapper.get('[aria-label="显示密码"]').trigger('click');
  expect(wrapper.get('input').attributes('type')).toBe('text');
  await wrapper.get('input').setValue('修改');
  await wrapper.get('[aria-label="清空"]').trigger('click');
  expect(wrapper.emitted('update:modelValue')).toEqual([['修改'], ['']]);
  expect(wrapper.emitted('clear')).toEqual([[]]);
  await wrapper.setProps({ type: 'textarea', showPassword: false, rows: 3 });
  expect(wrapper.get('textarea').attributes('rows')).toBe('3');
});

it('数值输入保留精度、上下限、插槽与 change 的旧值', async () => {
  const wrapper = mountCompat(compat.CompatInputNumber, { props: { min: 0, max: 9.99, precision: 2, modelValue: 1, controls: false }, slots: { suffix: 'kg' } });
  const input = wrapper.getComponent(globals.stubs.UInputNumber);
  expect(input.props('increment')).toBe(false);
  expect(input.props('formatOptions')).toEqual({ minimumFractionDigits: 2, maximumFractionDigits: 2 });
  input.vm.$emit('update:modelValue', 12);
  expect(wrapper.emitted('change')).toEqual([[9.99, 1]]);
  expect(wrapper.text()).toContain('kg');
});

it('原料数量六位数经过真实兼容控件时不被截断', () => {
  const wrapper = mountCompat(compat.CompatInputNumber, {
    props: { min: 0.000001, max: 10, precision: 6, modelValue: 1, controls: false },
  });
  const input = wrapper.getComponent(globals.stubs.UInputNumber);
  expect(input.props('formatOptions')).toEqual({ minimumFractionDigits: 6, maximumFractionDigits: 6 });
  input.vm.$emit('update:modelValue', 0.814123);
  expect(wrapper.emitted('update:modelValue')).toEqual([[0.814123]]);
});

it('按钮、标签及图标传递动态样式和操作', async () => {
  const wrapper = mountCompat(compat.CompatButton, { props: { type: 'danger', icon: Icon, circle: true }, slots: { default: '删除' } });
  expect(wrapper.getComponent(globals.stubs.UButton).props('color')).toBe('error');
  expect(wrapper.get('svg').exists()).toBe(true);
  await wrapper.get('button').trigger('click');
  expect(wrapper.emitted('click')).toHaveLength(1);
  const badge = mountCompat(compat.CompatTag, { props: { type: 'warning', effect: 'plain', closable: true }, slots: { default: '状态' } });
  expect(badge.getComponent(globals.stubs.UBadge).props('variant')).toBe('outline');
  await badge.get('button').trigger('click');
  expect(badge.emitted('close')).toHaveLength(1);
  expect(mountCompat(compat.CompatIcon, { props: { size: 20, icon: Icon } }).attributes('style')).toContain('20px');
});

it('警告和浮层保留触发位置、显隐、标题与正文插槽', () => {
  const alert = mountCompat(compat.CompatAlert, { props: { type: 'warning', showIcon: true, closable: false }, slots: { title: '标题', default: '正文' } });
  const surface = alert.getComponent(globals.stubs.UAlert);
  expect(surface.props()).toMatchObject({ color: 'warning', close: false, icon: 'i-lucide-triangle-alert' });
  expect(alert.text()).toBe('标题正文');
  const tooltip = mountCompat(compat.CompatTooltip, { props: { placement: 'bottom-end', disabled: true }, slots: { content: '详情', default: '帮助' } });
  expect(tooltip.getComponent(globals.stubs.UTooltip).props('content')).toMatchObject({ side: 'bottom', align: 'end' });
  expect(tooltip.text()).toBe('帮助详情');
  const popover = mountCompat(compat.CompatPopover, { props: { trigger: 'click' }, slots: { reference: '更多', default: '说明' } });
  popover.getComponent(globals.stubs.UPopover).vm.$emit('update:open', true);
  expect(popover.emitted('update:visible')).toEqual([[true]]);
  expect(popover.emitted('show')).toEqual([[]]);
  expect(popover.text()).toBe('更多说明');
});

it('开关更新业务值而非布尔值', async () => {
  const wrapper = mountCompat(compat.CompatSwitch, { props: { modelValue: 0, activeValue: 7, inactiveValue: 0, activeText: '启用', inactiveText: '禁用' } });
  await wrapper.get('button').trigger('click');
  expect(wrapper.emitted('change')).toEqual([[7]]);
  expect(wrapper.emitted('update:modelValue')).toEqual([[7]]);
  expect(wrapper.text()).toContain('启用');
});

it('单选保留旧 label 业务值并支持混合子项', async () => {
  const wrapper = mountCompat(compat.CompatRadioGroup, { props: { modelValue: 2 }, slots: { default: () => [
    h(compat.CompatRadio, { label: '其他' }, () => '其他原因'),
    h(compat.CompatRadioButton, { value: 2 }, () => '第二项'),
  ] } });
  const [one, two] = wrapper.findAll('input');
  expect(two.element.checked).toBe(true);
  expect(one.attributes('name')).toBe(two.attributes('name'));
  await one.setValue(true);
  expect(wrapper.emitted('change')).toEqual([['其他']]);
  expect(wrapper.text()).toContain('其他原因');
});

it('复选组保留数组值及选择上限', async () => {
  const wrapper = mountCompat(compat.CompatCheckboxGroup, { props: { modelValue: [1], max: 1 }, slots: { default: () => [
    h(compat.CompatCheckbox, { value: 1 }, () => '第一项'),
    h(compat.CompatCheckbox, { value: 2 }, () => '第二项'),
  ] } });
  const [one, two] = wrapper.findAll('input');
  expect(two.element.disabled).toBe(true);
  await one.setValue(false);
  expect(wrapper.emitted('update:modelValue')).toEqual([[[]]]);
  expect(wrapper.text()).toBe('第一项第二项');
});

it('页签切换保留命名值、标题与内容，并执行 beforeLeave', async () => {
  const wrapper = mountCompat(compat.CompatTabs, { props: { modelValue: 1, beforeLeave: (target: unknown) => target !== 3 },
    slots: { default: () => [
      h(compat.CompatTabPane, { name: 1 }, { label: () => '标题甲', default: () => '内容甲' }),
      h(compat.CompatTabPane, { name: 2, label: '标题乙' }, () => '内容乙'),
    ] } });
  const nuxt = wrapper.getComponent(globals.stubs.UTabs);
  nuxt.vm.$emit('update:modelValue', 3);
  nuxt.vm.$emit('update:modelValue', 2);
  await flushPromises();
  expect(wrapper.emitted('tab-change')).toEqual([[2]]);
  expect(wrapper.text()).toContain('标题甲');
  expect(wrapper.text()).toContain('内容乙');
});

it('外部路由切换后保留已经挂载的懒加载页签', async () => {
  const wrapper = mountCompat(compat.CompatTabs, {
    props: { modelValue: 'a' },
    slots: { default: () => [
      h(compat.CompatTabPane, { name: 'a', lazy: true }, () => '第一张'),
      h(compat.CompatTabPane, { name: 'b', lazy: true }, () => '第二张'),
    ] },
  });
  expect(wrapper.text()).toContain('第一张');
  expect(wrapper.text()).not.toContain('第二张');
  await wrapper.setProps({ modelValue: 'b' });
  expect(wrapper.text()).toContain('第一张');
  expect(wrapper.text()).toContain('第二张');
  expect(wrapper.emitted('tab-change')).toBeUndefined();
});

it('折叠面板保留业务 name 与标题插槽', () => {
  const wrapper = mountCompat(compat.CompatCollapse, { props: { accordion: true, modelValue: '' },
    slots: { default: () => h(compat.CompatCollapseItem, { name: 7 }, { title: () => '面板', default: () => '内容' }) } });
  const nuxt = wrapper.getComponent(globals.stubs.UAccordion);
  nuxt.vm.$emit('update:modelValue', '0');
  expect(wrapper.emitted('change')).toEqual([[7]]);
  expect(wrapper.text()).toBe('面板内容');
});

it('下拉菜单保留分组、禁用、命令原始值及显示事件', () => {
  const payload = { order: 5 };
  const wrapper = mountCompat(compat.CompatDropdown, { props: { trigger: 'click' }, slots: {
    default: '菜单', dropdown: () => h(compat.CompatDropdownMenu, {}, () => [
      h(compat.CompatDropdownItem, { command: payload }, () => '订单'),
      h(compat.CompatDropdownItem, { divided: true, disabled: true, title: '无成品批次' }, () => '禁用'),
    ]),
  } });
  const nuxt = wrapper.getComponent(globals.stubs.UDropdownMenu);
  const items = nuxt.props('items');
  expect(items).toHaveLength(2);
  expect(items[1][0].disabled).toBe(true);
  expect(wrapper.get('[title="无成品批次"]').text()).toBe('禁用');
  items[0][0].onSelect();
  nuxt.vm.$emit('update:open', true);
  expect(wrapper.emitted('command')).toEqual([[payload]]);
  expect(wrapper.emitted('visible-change')).toEqual([[true]]);
  expect(wrapper.text()).toContain('订单');
});

it('选择器转发分组选项、禁用与更新的原始值', () => {
  const wrapper = mountCompat(compat.CompatSelect, { slots: { default: () => [
    h(compat.CompatOption, { value: 3, label: '第三项' }),
    h(compat.CompatOptionGroup, { label: '一组', disabled: true }, () =>
      h(compat.CompatOption, { value: 4, label: '第四项' }, () => h('b', '自定义'))),
  ] } });
  const nuxt = wrapper.getComponent(globals.stubs.USelectMenu);
  expect(nuxt.props('items')[1][1]).toMatchObject({ disabled: true, value: 4 });
  expect(wrapper.get('b').text()).toBe('自定义');
  nuxt.vm.$emit('update:modelValue', 3);
  expect(wrapper.emitted('change')).toEqual([[3]]);
});

it('抽屉由 beforeClose 决定关闭，并保留方向、正文和页脚', () => {
  let close: (() => void) | undefined;
  const wrapper = mountCompat(compat.CompatDrawer, { props: { modelValue: true, direction: 'ltr', beforeClose: (done: () => void) => { close = done; } },
    slots: { header: '标题', default: '正文', footer: '页脚' } });
  const nuxt = wrapper.getComponent(globals.stubs.USlideover);
  expect(nuxt.props('side')).toBe('left');
  expect(wrapper.text()).toBe('标题正文页脚');
  nuxt.vm.$emit('update:open', false);
  expect(wrapper.emitted('update:modelValue')).toBeUndefined();
  close?.();
  expect(wrapper.emitted('update:modelValue')).toEqual([[false]]);
});

it('步骤、进度、统计显示原值和格式化插槽', () => {
  const steps = mountCompat(compat.CompatSteps, { props: { active: 1, direction: 'vertical' },
    slots: { default: () => h(compat.CompatStep, { title: '开工' }, { description: () => '详细进度' }) } });
  expect(steps.getComponent(globals.stubs.UStepper).props()).toMatchObject({ modelValue: 1, orientation: 'vertical' });
  expect(steps.text()).toContain('详细进度');
  const progress = mountCompat(compat.CompatProgress, { props: { percentage: 30, status: 'exception' },
    slots: { default: ({ percentage }: { percentage: number }) => '进度 ' + percentage } });
  expect(progress.text()).toBe('进度 30');
  expect(progress.getComponent(globals.stubs.UProgress).props('color')).toBe('error');
  const stat = mountCompat(compat.CompatStatistic, { props: { value: 1234.5, precision: 2 }, slots: { title: '总量', suffix: 'kg' } });
  expect(stat.text()).toBe('总量1,234.50kg');
});

it('网格、链接、面包屑、页头、结果与辅助组件保留渲染契约', async () => {
  const grid = mountCompat(compat.CompatRow, { props: { gutter: 20, align: 'middle' },
    slots: { default: () => h(compat.CompatCol, { span: 12, xs: 24 }, () => '列') } });
  expect(grid.attributes('style')).toContain('--compat-gutter: 20px');
  expect(grid.get('.compat-column').attributes('style')).toContain('--base-span: 50%');
  const crumbs = mountCompat(compat.CompatBreadcrumb, { props: { separator: '>' },
    slots: { default: () => h(compat.CompatBreadcrumbItem, { to: '/home' }, () => '首页') } });
  expect(crumbs.get('a').attributes('href')).toBe('/home');
  expect(crumbs.text()).toContain('>');
  const link = mountCompat(compat.CompatLink, { props: { href: '/details', icon: Icon }, slots: { default: '详情' } });
  expect(link.get('a').attributes('href')).toBe('/details');
  expect(link.get('svg').exists()).toBe(true);
  const header = mountCompat(compat.CompatPageHeader, { slots: { content: '当前页', extra: '帮助' } });
  await header.get('button').trigger('click');
  expect(header.emitted('back')).toEqual([[]]);
  expect(header.text()).toContain('当前页帮助');
  const result = mountCompat(compat.CompatResult, { props: { title: '处理完成', icon: 'success' }, slots: { extra: '继续' } });
  expect(result.getComponent(globals.stubs.UEmpty).props('icon')).toBe('i-lucide-circle-check');
  expect(result.text()).toBe('继续');
  expect(mountCompat(compat.CompatEmpty, { slots: { description: '暂无' } }).text()).toBe('暂无');
  expect(mountCompat(compat.CompatText, { props: { tag: 'p', type: 'warning' }, slots: { default: '提示' } }).get('p').classes()).toContain('text-warning');
  expect(mountCompat(compat.CompatDivider, { props: { direction: 'horizontal' }, slots: { default: '结束' } }).text()).toBe('结束');
});

it('时间选择保留步长和时段，时间线保留时间戳与内容', async () => {
  const time = mountCompat(compat.CompatTimeSelect, { props: { start: '09:00', end: '10:00', step: '00:30', modelValue: '09:00', minTime: '09:00' } });
  const select = time.getComponent(globals.stubs.USelect);
  expect(select.props('items').map((choice: { value: string }) => choice.value)).toEqual(['09:00', '09:30', '10:00']);
  expect(select.props('items')[0].disabled).toBe(true);
  select.vm.$emit('update:modelValue', '09:30');
  await time.get('[aria-label="清除时间"]').trigger('click');
  expect(time.emitted('update:modelValue')).toEqual([['09:30'], ['']]);
  const timeline = mountCompat(compat.CompatTimeline, { slots: { default: () => h(compat.CompatTimelineItem,
    { timestamp: '10:00', placement: 'top' }, () => '审核通过') } });
  expect(timeline.text()).toBe('10:00审核通过');
});
