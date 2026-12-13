import { describe, expect, it } from 'vitest';
import { isPathAllowedForRole } from '../guards';
import { createPinia, setActivePinia } from 'pinia';
import { usePermissionStore } from '@/store/modules/permission';

/**
 * 缺陷 9 (2026-09-01, LIUSHANMEN 生产走查): 采购订单详情上「查看财务详情」和
 * 「前往仓储收货任务」两个按钮对采购主管是**死链** —— 点了整页跳 `/403`,
 * 上下文全丢, 只能「返回上页」。
 *
 * 修法是按「点下去会不会 403」隐藏按钮。而路由守卫的 403 是**两道闸串联**:
 *   ① 角色路径白名单 (本函数)
 *   ② 模块闸 `permissionStore.canAccess(meta.module)`
 *
 * <h2>这个测试守的是「①不能被漏掉」</h2>
 * 最容易写错的实现是在组件里只写一句 `canAccess('finance')` 就算数 ——
 * 那只覆盖了 ②。下面 `finance_manager` 那两条用例正是**反例存在的证明**:
 * 它的白名单收了库存查询，仍然不允许进入仓储发货页面。
 *
 * ⇒ 只判 ② 会把按钮显示给一个点了必然 403 的角色 —— 缺陷 9 原样复发。
 *
 * ⚠️ 判定必须与 `beforeEach` **同源**(它现在调的就是本函数)。⛔ 不要在组件里
 * 另抄一份前缀匹配逻辑 —— 那是形态 D「同一个判定有两份, 它一定会漂」。
 */
describe('isPathAllowedForRole —— 角色路径白名单 (403 的第一道闸)', () => {
  describe('不在白名单表里的角色: 这道闸不约束它 (由模块闸单独裁决)', () => {
    it('采购主管去任何路径, 本闸都放行', () => {
      expect(isPathAllowedForRole('procurement_manager', '/finance/ar-ap')).toBe(true);
      expect(isPathAllowedForRole('procurement_manager', '/warehouse/materials')).toBe(true);
      expect(isPathAllowedForRole('procurement_manager', '/procurement/orders')).toBe(true);
    });

    it.each(['viewer', 'cashier', 'warehouse_manager'])('%s 的销售排行仍由模块闸裁决', role => {
      expect(isPathAllowedForRole(role, '/sales/reports/product-rank')).toBe(true);
    });

    it('⚠️ 所以采购主管的 403 来自**模块闸**, 不是本闸 —— 两道都要判', () => {
      // 这条用例本身不断言权限, 它记录的是「本闸放行 ≠ 进得去」这个事实,
      // 免得下一个人看到上面全是 true 就以为采购主管能进财务页。
      expect(isPathAllowedForRole('procurement_manager', '/finance/ar-ap')).toBe(true);
    });
  });

  describe('finance_manager: 在白名单表里, 本闸真的会拦', () => {
    it('白名单内的前缀放行', () => {
      expect(isPathAllowedForRole('finance_manager', '/finance/ar-ap')).toBe(true);
      expect(isPathAllowedForRole('finance_manager', '/warehouse/stocktakes')).toBe(true);
      expect(isPathAllowedForRole('finance_manager', '/workflow/my-created')).toBe(true);
    });

    it('允许业务查询和详情，默认权限不启用写操作', () => {
      setActivePinia(createPinia());
      const store = usePermissionStore();
      store.setRole('finance_manager');
      store.dbPermissions = { ...store.currentPermissions, procurement: 'r', production: 'r', sales: 'r', inventory: 'r', warehouse: '-' };
      for (const path of ['/procurement/orders', '/procurement/orders/PO-1', '/production/batches',
        '/production/batches/B-1', '/warehouse/materials', '/warehouse/inventory-query',
        '/sales/reports/product-rank']) {
        expect(isPathAllowedForRole('finance_manager', path), path).toBe(true);
      }
      for (const module of ['procurement', 'production', 'sales', 'inventory']) {
        expect(store.canRead(module), module).toBe(true);
        expect(store.canWrite(module), module).toBe(false);
      }
      expect(store.canAccess('warehouse')).toBe(false);
      expect(store.canWrite('warehouse')).toBe(false);
    });

    it('白名单外的路径一律拦下', () => {
      for (const path of ['/procurement/ai-purchase', '/production/plans', '/warehouse/shipments',
        '/warehouse/material-types', '/warehouse/unordered-inbound-applications',
        '/sales/orders/new', '/sales/reports/salesperson-performance']) {
        expect(isPathAllowedForRole('finance_manager', path), path).toBe(false);
      }
      expect(isPathAllowedForRole('finance_manager', '/system/users')).toBe(false);
    });
  });

  describe('前缀匹配的边界: 按路径段匹配, ⛔ 不是裸字符串 startsWith', () => {
    it('精确等于前缀本身 → 放行', () => {
      expect(isPathAllowedForRole('finance_manager', '/finance')).toBe(true);
    });

    it('前缀 + "/" 才算子路径 → 放行', () => {
      expect(isPathAllowedForRole('finance_manager', '/finance/ar-ap/detail')).toBe(true);
    });

    it('🔴 同前缀开头但不是子路径 → 拦下 ("/financexxx" ⊄ "/finance")', () => {
      // 裸 startsWith('/finance') 会把 /financexxx 放行 —— 这条钉住那个坑。
      expect(isPathAllowedForRole('finance_manager', '/financexxx')).toBe(false);
      expect(isPathAllowedForRole('finance_manager', '/warehouse/stocktakes-archive')).toBe(false);
    });
  });
});
