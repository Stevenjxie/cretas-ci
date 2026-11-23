const words = (list = '') => new Set(list.split(' ').filter(Boolean));
const direct = (component, props, rename = {}, values = {}) => ({
  component, props: words(props), rename, values,
});

const colors = { primary: 'primary', success: 'success', warning: 'warning', danger: 'error', info: 'info', error: 'error' };
const sizes = { large: 'lg', default: 'md', small: 'sm' };

export const mappings = {
  'el-button': direct('UButton', 'type size disabled loading autofocus tabindex link text plain native-type',
    { type: 'color', link: 'variant', text: 'variant', plain: 'variant', 'native-type': 'type' },
    { type: { ...colors, '': 'neutral' }, size: sizes, link: { '': 'link' }, text: { '': 'ghost' }, plain: { '': 'outline' } }),
  'el-tag': direct('UBadge', 'type size effect round', { type: 'color', effect: 'variant' }, { type: colors, size: sizes, effect: { plain: 'outline', dark: 'solid', light: 'soft' } }),
  'el-input': direct('UInput', 'type size placeholder disabled readonly autocomplete autofocus maxlength minlength clearable name id inputmode', { clearable: null }, { size: sizes, type: { text: 'text', password: 'password', number: 'number', email: 'email', search: 'search', tel: 'tel', url: 'url' } }),
  'el-select': direct('CompatSelect', 'multiple disabled clearable filterable placeholder size name id model-value loading loading-text teleported popper-class allow-create default-first-option collapse-tags collapse-tags-tooltip filter-method'),
  'el-option': direct('CompatOption', 'value label disabled'),
  'el-card': direct('UCard', 'shadow header', { shadow: null, header: null }),
  'el-alert': direct('CompatAlert', 'type title description effect closable', { type: 'color', effect: 'variant', closable: 'close' }, { type: colors, effect: { light: 'subtle', dark: 'solid' } }),
  'el-switch': direct('USwitch', 'disabled loading name id size', {}, { size: sizes }),
  'el-tooltip': direct('UTooltip', 'content disabled', { content: 'text' }),
  'el-empty': direct('UEmpty', 'description'),
  'el-icon': direct('span', '', {}),
  'el-text': direct('span', 'tag', { tag: null }),
  'el-radio': direct('CompatRadio', 'model-value label value disabled name'),
  'el-checkbox': direct('UCheckbox', 'disabled label name id indeterminate'),
  'el-divider': direct('USeparator', 'direction', { direction: 'orientation' }),
  'el-link': direct('ULink', 'href target rel disabled', { href: 'to' }),
  'el-badge': direct('CompatBadge', 'value hidden max is-dot show-zero type'),
  'el-progress': direct('UProgress', 'percentage status show-text', { percentage: 'model-value', status: 'color', 'show-text': 'status' }, { status: { success: 'success', warning: 'warning', exception: 'error' } }),
  'el-skeleton': direct('CompatSkeleton', 'loading rows animated count'),
  'el-table': direct('CompatTable', 'data row-key border stripe size height max-height empty-text highlight-current-row'),
  'el-table-column': direct('CompatTableColumn', 'prop label width min-width fixed formatter type align show-overflow-tooltip selectable index'),
  'el-form': direct('CompatForm', 'model rules label-width label-position inline disabled size validate-on-rule-change'),
  'el-form-item': direct('CompatFormItem', 'prop label required rules error label-width'),
  'el-dialog': direct('CompatDialog', 'model-value title width top fullscreen z-index before-close close-on-click-modal close-on-press-escape show-close destroy-on-close append-to-body align-center center'),
  'el-date-picker': direct('CompatDatePicker', 'model-value type value-format format disabled disabled-date unlink-panels clearable placeholder start-placeholder end-placeholder range-separator name id size'),
  'el-descriptions': direct('CompatDescriptions', 'title column border size direction'),
  'el-descriptions-item': direct('CompatDescriptionsItem', 'label span width min-width align label-align'),
  'el-pagination': direct('CompatPagination', 'current-page page-size total page-count page-sizes layout pager-count background small disabled hide-on-single-page'),
};

export const sharedAttributes = words('class style key ref title role tabindex id');
export const safeEvents = {
  'el-button': words('click focus blur'),
  'el-input': words('focus blur keydown keyup'),
  'el-alert': words('close'),
  'el-select': words('change clear'),
  'el-radio': words('change'),
  'el-table': words('selection-change row-click current-change'),
  'el-form': words('submit'),
  'el-dialog': words('open opened close closed'),
  'el-date-picker': words('change clear'),
  'el-pagination': words('current-change size-change change prev-click next-click update:current-page update:page-size'),
};

const compat = (name, props) => direct('Compat' + name, props);
export const extendedMappings = {
  'el-timeline': compat('Timeline', ''),
  'el-timeline-item': compat('TimelineItem', 'timestamp placement'),
  'el-time-select': compat('TimeSelect', 'model-value start end step min-time max-time clearable disabled placeholder size'),
  'el-tabs': compat('Tabs', 'model-value type tab-position stretch before-leave'),
  'el-tab-pane': compat('TabPane', 'label name disabled lazy'),
  'el-input-number': compat('InputNumber', 'model-value min max step precision controls controls-position step-strictly disabled readonly size placeholder clearable name id value-on-clear'),
  'el-radio-group': compat('RadioGroup', 'model-value disabled name size'),
  'el-radio-button': compat('RadioButton', 'model-value label value disabled name'),
  'el-row': compat('Row', 'gutter justify align tag'),
  'el-col': compat('Col', 'span offset push pull tag xs sm md lg xl'),
  'el-drawer': compat('Drawer', 'model-value size title direction close-on-click-modal close-on-press-escape show-close destroy-on-close append-to-body with-header modal before-close'),
  'el-statistic': compat('Statistic', 'value title precision decimal-separator group-separator prefix suffix value-style formatter'),
  'el-progress': compat('Progress', 'percentage status show-text stroke-width'),
  'el-dropdown': compat('Dropdown', 'trigger placement teleported disabled'),
  'el-dropdown-menu': compat('DropdownMenu', ''),
  'el-dropdown-item': compat('DropdownItem', 'command disabled divided'),
  'el-steps': compat('Steps', 'active direction finish-status process-status align-center simple space'),
  'el-step': compat('Step', 'title description icon'),
  'el-collapse': compat('Collapse', 'model-value accordion'),
  'el-collapse-item': compat('CollapseItem', 'title name disabled'),
  'el-popover': compat('Popover', 'visible title content width trigger placement show-after hide-after teleported show-arrow disabled'),
  'el-result': compat('Result', 'title sub-title icon'),
  'el-breadcrumb': compat('Breadcrumb', 'separator separator-icon'),
  'el-breadcrumb-item': compat('BreadcrumbItem', 'to replace'),
  'el-checkbox-group': compat('CheckboxGroup', 'model-value min max disabled'),
  'el-checkbox': compat('Checkbox', 'model-value label value true-value false-value disabled indeterminate name id'),
  'el-option-group': compat('OptionGroup', 'label disabled'),
  'el-link': compat('Link', 'href type underline disabled icon target rel'),
  'el-page-header': compat('PageHeader', 'title content icon'),
  'el-alert': compat('Alert', 'type title description effect closable show-icon center close-text'),
  'el-tooltip': compat('Tooltip', 'content placement disabled show-after effect teleported show-arrow'),
  'el-input': compat('Input', 'model-value type size placeholder disabled readonly autocomplete autofocus maxlength minlength clearable name id inputmode rows prefix-icon suffix-icon show-password show-word-limit'),
  'el-switch': compat('Switch', 'model-value disabled loading name id size active-text inactive-text active-value inactive-value inline-prompt'),
  'el-tag': compat('Tag', 'type size effect round closable icon'),
  'el-icon': compat('Icon', 'size color icon'),
  'el-button': compat('Button', 'type size disabled loading autofocus tabindex link text plain native-type icon loading-icon circle round'),
  'el-empty': compat('Empty', 'description image image-size'),
  'el-text': compat('Text', 'tag type size truncated line-clamp'),
  'el-divider': compat('Divider', 'direction content-position border-style'),
};

export const familyParents = {
  'el-timeline-item': ['el-timeline'], 'el-tab-pane': ['el-tabs'], 'el-collapse-item': ['el-collapse'], 'el-step': ['el-steps'],
  'el-dropdown-menu': ['el-dropdown'], 'el-dropdown-item': ['el-dropdown-menu'],
  'el-option-group': ['el-select'], 'el-option': ['el-select', 'el-option-group'],
};

export const familyChildren = {
  'el-table': ['el-table-column'], 'el-descriptions': ['el-descriptions-item'], 'el-form': ['el-form-item'],
  'el-select': ['el-option', 'el-option-group'], 'el-option-group': ['el-option'],
  'el-timeline': ['el-timeline-item'], 'el-tabs': ['el-tab-pane'], 'el-radio-group': ['el-radio', 'el-radio-button'],
  'el-checkbox-group': ['el-checkbox'], 'el-steps': ['el-step'], 'el-collapse': ['el-collapse-item'],
  'el-dropdown': ['el-dropdown-menu'], 'el-dropdown-menu': ['el-dropdown-item'], 'el-breadcrumb': ['el-breadcrumb-item'],
};
export const compatibleSlots = {
  'el-table': ['default', 'empty'], 'el-table-column': ['default', 'header'],
  'el-form-item': ['label'], 'el-dialog': ['default', 'header', 'footer'],
  'el-skeleton': ['template', 'default'], 'el-descriptions': ['title', 'extra'],
  'el-descriptions-item': ['label', 'default'], 'el-card': ['header', 'footer'],
  'el-tab-pane': ['label', 'default'], 'el-collapse-item': ['title', 'default'],
  'el-drawer': ['default', 'header', 'footer'], 'el-page-header': ['title', 'icon', 'content', 'breadcrumb', 'extra', 'default'],
  'el-statistic': ['title', 'prefix', 'suffix'], 'el-result': ['title', 'sub-title', 'icon', 'extra'],
  'el-select': ['loading', 'empty'], 'el-alert': ['title', 'default'], 'el-tooltip': ['content', 'default'], 'el-popover': ['reference', 'default'],
  'el-dropdown': ['dropdown', 'default'], 'el-input': ['prefix', 'suffix', 'prepend', 'append'],
  'el-input-number': ['prefix', 'suffix'], 'el-step': ['title', 'description', 'icon'],
  'el-empty': ['image', 'description', 'default'], 'el-progress': ['default'],
};
const model = (names = '') => words('update:model-value ' + names);
Object.assign(safeEvents, {
  'el-input': model('input change clear focus blur keydown keyup'),
  'el-time-select': model('change clear'),
  'el-input-number': model('change focus blur keydown keyup'),
  'el-switch': model('change'),
  'el-radio-group': model('change'),
  'el-radio-button': model('change'),
  'el-radio': model('change'),
  'el-checkbox-group': model('change'),
  'el-checkbox': model('change'),
  'el-tabs': model('tab-change'),
  'el-collapse': model('change'),
  'el-drawer': model('open opened close closed'),
  'el-dialog': model('open opened close closed'),
  'el-select': model('change clear visible-change blur focus'),
  'el-date-picker': model('change clear'),
  'el-dropdown': words('command visible-change'),
  'el-tag': words('click close'),
  'el-link': words('click'),
  'el-page-header': words('back'),
  'el-popover': words('show hide update:visible'),
  'el-card': words('click'),
});
export const modelTags = words('el-time-select el-input el-input-number el-switch el-checkbox el-checkbox-group el-select el-radio el-radio-group el-radio-button el-date-picker el-dialog el-drawer el-tabs el-collapse');
