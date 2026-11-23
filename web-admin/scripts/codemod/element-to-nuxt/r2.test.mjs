import assert from 'node:assert/strict';
import { test } from 'node:test';
import { compileTemplate, parse } from 'vue/compiler-sfc';
import { inspectElement, transform } from './transform.mjs';

const file = 'src/views/production/r2.vue';
const cases = [
  ["time select",'<el-time-select v-model="model" start="09:00" end="10:00" />',"TimeSelect"],
  ["timeline",'<el-timeline><el-timeline-item timestamp="09:00"><b>开始</b></el-timeline-item></el-timeline>',"Timeline TimelineItem"],
  ["tabs","<el-tabs v-model=\"model\" @tab-change=\"change\"><el-tab-pane :name=\"1\"><template #label>页签</template>内容</el-tab-pane></el-tabs>","Tabs TabPane"],
  ["number","<el-input-number v-model=\"model\" :min=\"0\" :precision=\"2\" :controls=\"false\" @change=\"change\"><template #suffix>kg</template></el-input-number>","InputNumber"],
  ["radio","<el-radio-group v-model=\"model\" @change=\"change\"><el-radio label=\"其他\">其他原因</el-radio><el-radio-button :value=\"2\">乙</el-radio-button></el-radio-group>","RadioGroup Radio RadioButton"],
  ["layout","<el-row :gutter=\"12\" align=\"middle\"><el-col :span=\"12\" :xs=\"24\">内容</el-col></el-row>","Row Col"],
  ["drawer","<el-drawer :model-value=\"model\" direction=\"ltr\" @update:model-value=\"change\"><template #footer>关闭</template></el-drawer>","Drawer"],
  ["statistic","<el-statistic :value=\"12\" :precision=\"2\"><template #suffix>千克</template></el-statistic>","Statistic"],
  ["progress","<el-progress :percentage=\"53\" status=\"exception\"><template #default=\"{ percentage }\">{{ percentage }}</template></el-progress>","Progress"],
  ["dropdown","<el-dropdown trigger=\"click\" @command=\"change\"><button>菜单</button><template #dropdown><el-dropdown-menu><el-dropdown-item :command=\"2\" divided>乙</el-dropdown-item></el-dropdown-menu></template></el-dropdown>","Dropdown DropdownMenu DropdownItem"],
  ["steps","<el-steps :active=\"2\"><el-step title=\"初始\" :icon=\"icon\" /><el-step><template #description>说明</template></el-step></el-steps>","Steps Step"],
  ["collapse","<el-collapse :model-value=\"model\" @update:model-value=\"change\"><el-collapse-item :name=\"2\"><template #title>面板</template>内容</el-collapse-item></el-collapse>","Collapse CollapseItem"],
  ["popover","<el-popover v-model:visible=\"model\" placement=\"right-start\"><template #reference><button>展开</button></template>内容</el-popover>","Popover"],
  ["result","<el-result title=\"完成\" icon=\"success\"><template #extra><button>确定</button></template></el-result>","Result"],
  ["breadcrumb","<el-breadcrumb separator=\">\"><el-breadcrumb-item to=\"/\">主页</el-breadcrumb-item></el-breadcrumb>","Breadcrumb BreadcrumbItem"],
  ["checkbox","<el-checkbox-group v-model=\"model\" :max=\"1\"><el-checkbox label=\"其他\"><b>其他原因</b></el-checkbox></el-checkbox-group>","CheckboxGroup Checkbox"],
  ["option group","<el-select :model-value=\"model\" @update:model-value=\"change\"><el-option-group label=\"常用\"><el-option :value=\"1\" label=\"甲\"><b>甲</b></el-option></el-option-group></el-select>","Select OptionGroup Option"],
  ["link","<el-link href=\"/a\" type=\"danger\" :underline=\"false\" @click=\"change\">详情</el-link>","Link"],
  ["page header","<el-page-header :icon=\"icon\" @back=\"change\"><template #extra>帮助</template></el-page-header>","PageHeader"],
  ["alert","<el-alert :type=\"status\" :closable=\"false\" show-icon><template #title>提示</template>正文</el-alert>","Alert"],
  ["tooltip","<el-tooltip content=\"说明\" placement=\"bottom-end\"><template #content>说明</template><button>帮助</button></el-tooltip>","Tooltip"],
  ["textarea","<el-input v-model=\"model\" type=\"textarea\" :rows=\"3\" clearable show-word-limit :maxlength=\"64\" />","Input"],
  ["password input","<el-input :model-value=\"model\" clearable show-password :prefix-icon=\"icon\" @clear=\"change\" />","Input"],
  ["switch","<el-switch :model-value=\"model\" :active-value=\"1\" :inactive-value=\"0\" active-text=\"启用\" @change=\"change\" />","Switch"],
  ["tag","<el-tag :type=\"status\" :effect=\"model\" closable @close=\"change\">状态</el-tag>","Tag"],
  ["icons","<el-button :icon=\"icon\" circle @click=\"change\" /><el-icon :size=\"20\" :icon=\"icon\" />","Button Icon"],
  ["empty","<el-empty :image-size=\"24\"><template #description>暂无数据</template></el-empty>","Empty"],
  ["text/divider","<el-divider content-position=\"left\"><el-text type=\"warning\">注意</el-text></el-divider>","Divider Text"],
];
for (const [name, template, replacements] of cases) {
  test('R2 maps ' + name + ' and preserves the second pass', () => {
    const setup = "<script setup>const model = null; const change = () => {}; const icon = {}; const status = 'success';</script>";
    const result = transform(setup + '<template>' + template + '</template>', file);
    for (const component of replacements.split(' ')) assert.match(result.code, new RegExp('<Compat' + component + '(?:[\\s/>])'));
    assert.deepEqual(inspectElement(result.code, file), { tags: {}, imports: [] });
    assert.equal(result.code, transform(result.code, file).code);
    assert.deepEqual(compileTemplate({ id: 'r2', filename: file, source: parse(result.code).descriptor.template.content }).errors, []);
  });
}

test('严口径区分注释、导入、类型导入和普通文本', () => {
  const source = '<script lang="ts">import type { FormInstance } from "element-plus"; const text = "element-plus";</script><script setup>const loader = () => import("element-plus/es");</script><template><!-- <el-input /> --><div>&lt;el-input /&gt;</div></template>';
  const found = inspectElement(source, file);
  assert.deepEqual(found.tags, {});
  assert.deepEqual(found.imports.map(row => row.module), ['element-plus', 'element-plus/es']);
});
test('不完整子组件让整组保留，已有兼容导入能够复用', () => {
  const setup = '<script setup>import { CompatTabs } from "@/components/compat";const model = "x";</script>';
  const invalid = transform(setup + '<template><el-tabs v-model="model"><el-tab-pane closable /></el-tabs></template>', file);
  assert.deepEqual(inspectElement(invalid.code, file).tags, { 'el-tabs': 1, 'el-tab-pane': 1 });
  const valid = transform(setup + '<template><el-tabs v-model="model"><el-tab-pane label="名称" /></el-tabs></template>', file);
  assert.equal(valid.code.match(/import \{ CompatTabs \}/g).length, 1);
  assert.match(valid.code, /<CompatTabs v-model="model"><CompatTabPane :label=/);
});
test('接口、比较值及对象查找键保留，界面文本抽键', () => {
  const source = "<script setup>const request = () => {}; request({ label: '下发标题', status: '待审' }); const checked = code === '已收'; const labels = { '箱': 1 }; const option = { label: '显示文本', value: '包装' };</script><template><div /></template>";
  const result = transform(source, file);
  assert.deepEqual(Object.values(result.catalog), ['显示文本']);
  assert.equal(result.retainedBusinessLiterals.length, 5);
  for (const text of ['下发标题', '待审', '已收', '箱', '包装']) assert.ok(result.code.includes("'" + text + "'"));
  assert.equal(result.code, transform(result.code, file).code);
});

test('复用试点消息绑定并提取条件分支文本，条件业务值留原样', () => {
  const source = "<script setup>import { useCompatMessages } from '@/components/compat/messages'; const { ElMessage: notify } = useCompatMessages(); notify.success(mode === '编辑' ? '保存完成' : '创建完成');</script><template><div /></template>";
  const result = transform(source, file);
  assert.deepEqual(Object.values(result.catalog), ['保存完成', '创建完成']);
  assert.match(result.code, /mode === '编辑'/);
  assert.equal(result.retainedBusinessLiterals[0].reason, '比较值');
  assert.equal(result.code, transform(result.code, file).code);
});

test('布局容器内的单选项随组迁移，保留不支持的组及所有单选项', () => {
  const setup = '<script setup>const model = 1</script>';
  const template = '<template><el-radio-group v-model="model"><div><el-radio :value="1">选项</el-radio></div></el-radio-group></template>';
  const migrated = transform(setup + template, file);
  assert.deepEqual(inspectElement(migrated.code, file).tags, {});
  assert.match(migrated.code, /<CompatRadio :value="1"/);
  const manual = transform(setup + template.replace(':value="1"', ':value="1" border'), file);
  assert.deepEqual(inspectElement(manual.code, file).tags, { 'el-radio-group': 1, 'el-radio': 1 });
});
