import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { flushPromises, mount } from '@vue/test-utils';
import ElementPlus from 'element-plus';
import { defineComponent } from 'vue';

import { setExplicitLocale } from '@/i18n/preferences';
import * as enumDisplay from '@/utils/enumDisplay';
import EmployeeList from '../list.vue';

vi.mock('@/store/modules/auth', () => ({ useAuthStore: () => ({}) }));
vi.mock('@/store/modules/permission', () => ({ usePermissionStore: () => ({ canWrite: () => true }) }));

const { enumLabel } = enumDisplay;

afterEach(() => {
    vi.restoreAllMocks();
    setExplicitLocale();
});

/**
 * 员工档案的「角色」「部门」不许以英文码示人。
 *
 * <h2>prod 实测（六膳门员工档案）</h2>
 *
 * <p>同一列一半中文一半英文码：5 个人的角色显示 `yield_operator`，旁边的人显示「质检员」；
 * 部门列显示 `production`。
 *
 * <h2>根因：又一张私有映射表</h2>
 *
 * <p>页面里的 `getRoleText` 硬抄了 18 个角色码，而权威表 `enumDisplay.ROLE_LABELS`
 * 有 30 个 —— 漏掉的 12 个直接以英文原样示人。这是今晚撞到的**第三张**同形私有表
 * （前两张：单位别名、OA 的 MODULE_LABELS），修法一样：委托权威表，别另抄一份。
 *
 * <p>部门那列则是页面**已经加载了** `/departments/active`，只是没拿来翻译，
 * 直接回落到后端给的英文码。
 *
 * <p>⛔ 两处都保留「翻不出就回落原值」：不编造名字。用户看到码至少知道要去哪里查，
 * 看到一个编出来的名字反而会以为系统认识它。
 */
describe('员工档案的角色与部门显示', () => {
    const source = readFileSync(
        resolve(process.cwd(), 'src/views/hr/employees/list.vue'),
        'utf-8',
    );

    it('阳性对照: 源码读得到', () => {
        expect(source).toContain('getRoleText');
    });

    it('角色必须委托权威表, 不许再抄一份私有映射', () => {
        expect(source).toContain("import { enumLabel } from '@/utils/enumDisplay'");
        expect(source).toContain('return enumLabel(role);');
        // 反向断言: 私有表的特征条目不许再出现
        expect(source, '又抄了一份私有角色表').not.toContain("factory_super_admin: '工厂总监'");
        expect(source).not.toContain("quality_inspector: '质检员'");
    });

    it('🔴 权威表认识 yield_operator —— 正是私有表漏掉、prod 上以英文示人的那个', () => {
        expect(enumLabel('yield_operator')).not.toContain('yield_operator');
        expect(enumLabel('yield_operator')).not.toContain('未知状态');
    });

    it('创建员工的角色下拉必须覆盖工厂可分配岗位，并用权威表显示名称', async () => {
        const roleCodesBlock = source.match(
            /const EMPLOYEE_ROLE_CODES = \[([\s\S]*?)\] as const;/,
        )?.[1];
        expect(roleCodesBlock, '没有读到员工角色码清单').toBeTruthy();

        const roleCodes = Array.from(roleCodesBlock!.matchAll(/'([^']+)'/g), (match) => match[1]);
        expect(roleCodes).toEqual(expect.arrayContaining([
            'production_manager',
            'production_clerk',
            'quality_controller',
            'cashier',
            'team_leader',
            'group_leader',
            'yield_operator',
            'viewer',
        ]));
        expect(new Set(roleCodes).size).toBe(roleCodes.length);
        // 2026-09-01 owner 裁定改名 —— 这条断言此前钉的是「与 approvalDirectory 措辞一致」,
        // 而 yield_operator 那一条并不是措辞差异, 是名字指错了事(枚举职责是报工写入,
        // 与出成率无关; 挂它的账号叫 baogong00X)。⇒ 守的东西没变(权威表给正确名字),
        // 变的是「什么才算正确」。
        expect(enumLabel('yield_operator')).toBe('报工操作员');
        const expectedOptions = () => roleCodes.map(value => ({ value, label: enumLabel(value) }));
        const expectedChinese = expectedOptions();
        const renderLabel = vi.spyOn(enumDisplay, 'enumLabel');
        const wrapper = mount(EmployeeList, {
            global: {
                plugins: [ElementPlus],
                stubs: {
                    ElDialog: defineComponent({
                        props: { modelValue: Boolean },
                        setup: (props, { slots }) => () => props.modelValue ? slots.default?.() : null,
                    }),
                },
            },
        });
        const createButton = wrapper.findAll('button').find(button => button.text() === '添加员工');
        expect(createButton).toBeDefined();
        await createButton!.trigger('click');
        await flushPromises();

        const roleSelect = wrapper.findAllComponents({ name: 'ElSelect' })
            .find(select => select.props('placeholder') === '请选择角色');
        expect(roleSelect).toBeDefined();
        const options = () => roleSelect!.findAllComponents({ name: 'ElOption' }).map(option => ({
            value: option.props('value'),
            label: option.props('label'),
        }));
        expect(options()).toEqual(expectedChinese);
        expect(renderLabel.mock.calls).toEqual(roleCodes.map(value => [value]));

        renderLabel.mockClear();
        setExplicitLocale('en-US');
        await flushPromises();
        const englishOptions = options();
        expect(renderLabel.mock.calls).toEqual(roleCodes.map(value => [value]));
        expect(englishOptions).toEqual(expectedOptions());
        expect(englishOptions.find(option => option.value === 'yield_operator')?.label).not.toBe('报工操作员');
    });

    it('非必填手机号为空时不向后端发送空字符串', () => {
        expect(source).toContain('phone: formData.phone.trim() || undefined,');
        expect(source).not.toContain('phone: formData.phone,');
    });

    it('对照: 私有表原本就有的角色仍然正确', () => {
        expect(enumLabel('quality_inspector')).toBe('质检员');
        expect(enumLabel('warehouse_manager')).toBe('仓储主管');
    });

    it('部门要用已加载的部门列表翻译, 不直接摆英文码', () => {
        expect(source).toContain('resolveDepartmentText');
        expect(source).toContain('departments.value.find');
    });

    it('⛔ 翻不出时回落原值, 不编造名字', () => {
        expect(source).toContain('return matched ? matched.name : code;');
        expect(source).not.toContain('未知部门');
    });
});
