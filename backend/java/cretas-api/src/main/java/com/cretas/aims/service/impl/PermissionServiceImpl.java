package com.cretas.aims.service.impl;

import com.cretas.aims.entity.User;
import com.cretas.aims.entity.config.FactoryModuleConfig;
import com.cretas.aims.entity.enums.FactoryUserRole;
import com.cretas.aims.entity.permission.PlatformRolePermission;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.config.FactoryModuleConfigRepository;
import com.cretas.aims.repository.permission.PlatformRolePermissionRepository;
import com.cretas.aims.service.PermissionService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * 权限服务实现
 *
 * @author Cretas Team
 * @version 2.0.0
 * @since 2025-12-27
 */
@Service
public class PermissionServiceImpl implements PermissionService {

    private static final Logger log = LoggerFactory.getLogger(PermissionServiceImpl.class);

    @Autowired(required = false)
    private PlatformRolePermissionRepository platformRepo;

    @Autowired(required = false)
    private FactoryModuleConfigRepository factoryConfigRepo;

    @Autowired(required = false)
    private com.cretas.aims.service.platform.PlatformEmployeeModulePermissions employeeModulePermissions;

    @PersistenceContext
    private EntityManager entityManager;

    /** 可配置默认岗位的权限码读工厂阈值; 没有这个 bean (单测直接 new) 时按默认名单。 */
    @Autowired(required = false)
    private com.cretas.aims.service.canvas.ThresholdResolverService thresholdResolver;

    /** 按人授权名单只认本厂账号 (users.factory_id = 本厂); 没有这个 bean (单测直接 new) 时名单一律不生效。 */
    @Autowired(required = false)
    private com.cretas.aims.repository.UserRepository userRepository;

    // 简易 TTL cache: permissionKey -> [expiresAtMs, Boolean]
    // Key: userId:permissionCode:factoryId
    // TTL: 5 minutes. Cleared on any matrix update via invalidateCache().
    private final Map<String, long[]> resolveCache = new ConcurrentHashMap<>();
    private final Map<String, Boolean> resolveResult = new ConcurrentHashMap<>();
    private static final long CACHE_TTL_MS = 5 * 60 * 1000;
    private static final String LEGACY_IMPORT_PERMISSION = "inventory:legacy_import";
    public static final String PERMISSION_AVAILABILITY_MESSAGE = "权限配置暂时无法读取，请稍后重试";

    /**
     * 清除权限解析缓存. L1/L2 PUT API 调用时触发.
     */
    public void invalidateCache() {
        resolveCache.clear();
        resolveResult.clear();
    }

    /**
     * 兜底矩阵的只读快照 (role_code -> module_code -> legacy level).
     *
     * <p>唯一消费方: {@code PermissionMatrixViewService} —— 权限矩阵只读页要把
     * 「L1 表怎么说」和「这份兜底怎么说」并排摆出来。⛔ 不是给鉴权路径用的:
     * {@link #hasPermission} 里这份只在 L2/L1 都没有行时才生效, 直接读它会读出
     * <b>不是实际生效值</b>的东西 (形态 A: 量的不是想知道的那个数)。
     *
     * <p>返回不可变副本, 调用方改不动这份静态矩阵。
     */
    public static Map<String, Map<String, String>> hardcodedMatrixSnapshot() {
        Map<String, Map<String, String>> snapshot = new LinkedHashMap<>();
        for (FactoryUserRole role : FactoryUserRole.values()) {
            Map<String, String> perms = PERMISSION_MATRIX.get(role);
            if (perms == null) {
                continue;
            }
            snapshot.put(role.name(), Collections.unmodifiableMap(new LinkedHashMap<>(perms)));
        }
        return Collections.unmodifiableMap(snapshot);
    }

    /** 兜底矩阵声明的模块清单 (ALL_MODULES 的只读视图)。 */
    public static List<String> hardcodedModules() {
        return Collections.unmodifiableList(ALL_MODULES);
    }

    /**
     * 模块列表
     */
    private static final List<String> ALL_MODULES = Arrays.asList(
            "dashboard", "production", "warehouse", "quality",
            "procurement", "sales", "hr", "equipment", "finance", "system", "analytics",
            "scheduling", "work_report", "inventory", "report",
            "rd", "operations", "batch_cost_analysis"
    );

    /**
     * 角色权限矩阵 (内存缓存)
     * 格式: role -> module -> permission_type (none/read/write/read_write)
     */
    private static final Map<FactoryUserRole, Map<String, String>> PERMISSION_MATRIX = new HashMap<>();

    static {
        // 初始化权限矩阵
        initPermissionMatrix();
    }

    // ==================== 审批权限码 (纪律排查 B1–B3/B11/B15, Steve 2026-11-10) ====================
    //
    // 「谁能审批按权限, 不按岗位名」: 每类审批一个专门的权限码 (模块码 + approve 动作), 各厂可在权限配置里
    // 改授给哪些岗位 (L2 工厂覆盖 / L1 平台默认)。⛔ 不映射到 production:approve / quality:approve 这类宽权限
    // —— 那会把审批权顺手发给操作员、质检员、班组长。
    //
    // 没有任何配置时的默认 = 改动前写死的名单, 谁能批和以前完全一样:
    //   · 报工撤回 / 盘点差异 / 质检处置特批: 默认写在下面兜底矩阵里 (与旧名单逐个对应);
    //   · 改价 / 退款: 以前没有岗位名单, 门槛是 finance(/sales):read_write ⇒ 默认「跟着那几个模块走」
    //     (见 APPROVAL_DEFAULT_FROM_MODULES), 连同各厂对 finance/sales 的现有配置一起原样继承。
    public static final String APPROVAL_REPORT_REVERSAL = "approval_report_reversal";
    public static final String APPROVAL_STOCKTAKE = "approval_stocktake";
    public static final String APPROVAL_QUALITY_DISPOSITION = "approval_quality_disposition";
    public static final String APPROVAL_PRICE_ADJUSTMENT = "approval_price_adjustment";
    public static final String APPROVAL_REFUND = "approval_refund";
    /** BOM 调价建议 (采购价变动 → 配方行价) 的批准 / 驳回 (D-S5-09, 2026-11-11)。 */
    public static final String APPROVAL_BOM_PRICE_ADJUSTMENT = "approval_bom_price_adjustment";

    /** 五个审批权限码 (模块码), 按审批类型。 */
    public static final List<String> APPROVAL_MODULES = List.of(
            APPROVAL_REPORT_REVERSAL, APPROVAL_STOCKTAKE, APPROVAL_QUALITY_DISPOSITION,
            APPROVAL_PRICE_ADJUSTMENT, APPROVAL_REFUND, APPROVAL_BOM_PRICE_ADJUSTMENT);

    /**
     * 没有 L2 / L1 配置时, 这几个审批码的默认 = 「这些模块里任一是 read_write」(改动前接口上的门槛原样)。
     * 改价: 原 {@code @RequirePermission({"finance:read_write", "sales:read_write"})};
     * 退款: 原 {@code @RequirePermission("finance:read_write")}。
     */
    static final Map<String, List<String>> APPROVAL_DEFAULT_FROM_MODULES = Map.of(
            APPROVAL_PRICE_ADJUSTMENT, List.of("finance", "sales"),
            APPROVAL_REFUND, List.of("finance"));

    /**
     * 默认授权的模块前提 (#1580 权限独立审查 2): 改动前撤回审批 = production:read_write <b>且</b> 岗位名单,
     * 质检处置 = quality:read_write <b>且</b> 岗位名单。默认授权必须与该模块的<b>有效</b>级别取交集
     * (含工厂 L2、平台 L1、个人覆盖) —— 否则某厂把生产经理的 production 降成只读, 以前批不了, 现在却能批。
     * 显式配置了审批码 (L2 / L1) 的按显式配置走, 不再叠这个前提。盘点差异审批改动前没有模块前提。
     */
    static final Map<String, String> APPROVAL_DEFAULT_REQUIRES_MODULE = Map.of(
            APPROVAL_REPORT_REVERSAL, "production",
            APPROVAL_QUALITY_DISPOSITION, "quality");

    /**
     * BOM 调价审批 (D-S5-09, 2026-11-11) 的默认: 改动前的门槛是 production / rd / finance 任一 read_write,
     * 但 production:read_write 含操作员、班组长等一线岗位 —— 与上面「不把审批权顺手发给一线」相悖。
     * 所以默认 = 兜底矩阵里登记的岗位 (改动前能批的岗位去掉一线: 调度 / 部门管理员 / 生产经理 / 销售经理 /
     * 财务经理 / 权限管理员, 超管恒有) <b>且</b> 这三个模块里任一有效级别仍是 read_write (某厂把它降成只读
     * 后, 以前批不了的现在也批不了)。一线岗位要批, 由工厂在「谁能审批」里显式授权。
     */
    static final Map<String, List<String>> APPROVAL_DEFAULT_REQUIRES_ANY_MODULE = Map.of(
            APPROVAL_BOM_PRICE_ADJUSTMENT, List.of("production", "rd", "finance"));

    private static void initPermissionMatrix() {
        // factory_super_admin: 所有模块读写
        Map<String, String> superAdminPerms = new HashMap<>();
        ALL_MODULES.forEach(m -> superAdminPerms.put(m, "read_write"));
        // 审批码默认: 质检处置特批旧名单含 permission_admin (它与超管共用这张表), 撤回 / 盘点的旧名单不含 ⇒ 只放这一个
        superAdminPerms.put(APPROVAL_QUALITY_DISPOSITION, "read_write");
        superAdminPerms.put(APPROVAL_BOM_PRICE_ADJUSTMENT, "read_write");   // 权限管理员共用这张表, 改动前能批
        PERMISSION_MATRIX.put(FactoryUserRole.factory_super_admin, superAdminPerms);

        // platform_admin: 平台级, 同 super_admin (所有模块读写)
        Map<String, String> platformAdminPerms = new HashMap<>();
        ALL_MODULES.forEach(m -> platformAdminPerms.put(m, "read_write"));
        PERMISSION_MATRIX.put(FactoryUserRole.platform_admin, platformAdminPerms);

        // dispatcher (调度): 生产读写 + 全模块只读 + 数据分析读写
        Map<String, String> dispatcherPerms = new HashMap<>();
        dispatcherPerms.put("dashboard", "read_write");
        dispatcherPerms.put("production", "read_write");
        dispatcherPerms.put("warehouse", "read");
        dispatcherPerms.put("quality", "read");
        dispatcherPerms.put("procurement", "read");
        dispatcherPerms.put("sales", "read_write"); // Apr 18 2026 bug #45: 调度员需能提交/审核/驳回 SO (协调生产发货)
        dispatcherPerms.put("hr", "read");
        dispatcherPerms.put("equipment", "read");
        dispatcherPerms.put("finance", "read");     // 新增: 可查看财务分析
        dispatcherPerms.put("system", "read");
        dispatcherPerms.put("analytics", "read_write"); // 新增: 数据分析中心
        dispatcherPerms.put("scheduling", "read_write");
        dispatcherPerms.put("work_report", "read_write");
        dispatcherPerms.put("inventory", "read");
        dispatcherPerms.put("report", "read");
        dispatcherPerms.put("rd", "read_write");  // 调度协调 RD 样品到生产
        dispatcherPerms.put(APPROVAL_BOM_PRICE_ADJUSTMENT, "read_write");   // 部门管理员共用这张表
        PERMISSION_MATRIX.put(FactoryUserRole.dispatcher, dispatcherPerms);

        // production_manager (生产经理): 2026-08-21 从 dispatcher 拆出独立权限对象.
        // owner 拍板 —— 之前 put(production_manager, dispatcherPerms) 让生产经理拿到
        // 调度岗的全模块只读(含 hr/finance/system), 侧边栏跟 admin 差不多。
        // 生产/报工/调度读写; 质量/设备/采购/仓储/库存/报表/销售/研发只读; 不碰 hr/finance/system。
        Map<String, String> productionManagerPerms = new HashMap<>();
        productionManagerPerms.put("dashboard", "read_write");
        productionManagerPerms.put("production", "read_write");
        productionManagerPerms.put("work_report", "read_write");
        productionManagerPerms.put("scheduling", "read_write");
        productionManagerPerms.put("quality", "read");
        productionManagerPerms.put("equipment", "read");
        productionManagerPerms.put("procurement", "read");
        productionManagerPerms.put("warehouse", "read");
        productionManagerPerms.put("inventory", "read");
        productionManagerPerms.put("report", "read");
        productionManagerPerms.put("analytics", "read"); // 从 dispatcher 的 rw 降级
        productionManagerPerms.put("rd", "read");         // 从 dispatcher 的 rw 降级
        // sales: dispatcher 的 rw 是 Apr 18 2026 bug #45 给调度岗的理由(协调生产发货),
        // 不套用到生产经理 —— 生产经理只需看订单排产, 不提交/审核 SO。
        productionManagerPerms.put("sales", "read");
        // 报工撤回审批默认 (旧名单: factory_super_admin / production_manager)
        productionManagerPerms.put(APPROVAL_REPORT_REVERSAL, "read_write");
        productionManagerPerms.put(APPROVAL_BOM_PRICE_ADJUSTMENT, "read_write");
        PERMISSION_MATRIX.put(FactoryUserRole.production_manager, productionManagerPerms);

        // production_clerk (生产文员): 2026-08-21 新增. owner 原话「蹲在电脑前审核报工数据、
        // 录入数据、看生产情况、有新产品简单添加一下」——「有新产品简单添加一下」选了
        // 「基础数据全给」档: ProductTypeController 的增/改/删/批量停用端点门禁是
        // production:read_write OR rd:read_write (requireAll=false), 这里的 production:rw
        // 已经满足, 不需要额外模块。审核报工的角色白名单额外加进
        // ProcessWorkReportingController 的 @RequireRole。
        Map<String, String> productionClerkPerms = new HashMap<>();
        productionClerkPerms.put("dashboard", "read");
        productionClerkPerms.put("production", "read_write");
        productionClerkPerms.put("work_report", "read_write");
        productionClerkPerms.put("report", "read");
        productionClerkPerms.put("analytics", "read");
        productionClerkPerms.put("inventory", "read");
        productionClerkPerms.put("warehouse", "read");
        PERMISSION_MATRIX.put(FactoryUserRole.production_clerk, productionClerkPerms);

        // quality_manager
        Map<String, String> qualityManagerPerms = new HashMap<>();
        qualityManagerPerms.put("dashboard", "read");
        qualityManagerPerms.put("production", "read");
        qualityManagerPerms.put("quality", "read_write");
        qualityManagerPerms.put("rd", "read");  // QA 审核样品但不创建
        // 质检处置 / 特批审批默认 (旧名单: quality_manager / factory_super_admin / permission_admin)
        qualityManagerPerms.put(APPROVAL_QUALITY_DISPOSITION, "read_write");
        PERMISSION_MATRIX.put(FactoryUserRole.quality_manager, qualityManagerPerms);

        // workshop_supervisor
        Map<String, String> workshopPerms = new HashMap<>();
        workshopPerms.put("dashboard", "read");
        workshopPerms.put("production", "read_write");
        workshopPerms.put("warehouse", "read");
        workshopPerms.put("quality", "read_write"); // #963 same-cause: 车间主任需读质检/缺陷列表(原 write-only→read 全 403)
        workshopPerms.put("hr", "read");
        workshopPerms.put("equipment", "read");
        workshopPerms.put("scheduling", "read");
        workshopPerms.put("work_report", "read_write");
        workshopPerms.put("report", "read");
        workshopPerms.put("rd", "read");
        PERMISSION_MATRIX.put(FactoryUserRole.workshop_supervisor, workshopPerms);

        // team_leader (大组长) — 车间主任下一级,去掉 hr/report 审批类
        Map<String, String> teamLeaderPerms = new HashMap<>();
        teamLeaderPerms.put("dashboard", "read");
        teamLeaderPerms.put("production", "read_write");
        teamLeaderPerms.put("warehouse", "read");
        teamLeaderPerms.put("quality", "read_write"); // #963 same-cause: 大组长读本线质检结果(write-only 读 403)
        teamLeaderPerms.put("equipment", "read");
        teamLeaderPerms.put("scheduling", "read");
        teamLeaderPerms.put("work_report", "read_write");
        teamLeaderPerms.put("rd", "read");
        PERMISSION_MATRIX.put(FactoryUserRole.team_leader, teamLeaderPerms);

        // group_leader (小组长) — 只管本组,去掉 scheduling 全局查看
        Map<String, String> groupLeaderPerms = new HashMap<>();
        groupLeaderPerms.put("dashboard", "read");
        groupLeaderPerms.put("production", "read_write");
        groupLeaderPerms.put("quality", "read_write"); // #963 same-cause: 小组长读本组质检结果(write-only 读 403)
        groupLeaderPerms.put("equipment", "read");
        groupLeaderPerms.put("work_report", "read_write");
        PERMISSION_MATRIX.put(FactoryUserRole.group_leader, groupLeaderPerms);

        // quality_inspector
        // Issue #812 fix (2026-05-17): grant read_write (was "write" only).
        // Inspector needs to GET inspection records they created + GET defect
        // lists (which require quality:read / quality:read_write). The "write"
        // legacy level fails checkAction("read_write") AND checkAction("read"),
        // blocking both POST /quality/inspections AND GET /quality-defects.
        // The role name literally is "inspector" — they need both read AND write.
        Map<String, String> inspectorPerms = new HashMap<>();
        inspectorPerms.put("dashboard", "read");
        inspectorPerms.put("production", "read");
        inspectorPerms.put("quality", "read_write");
        inspectorPerms.put("work_report", "read");
        PERMISSION_MATRIX.put(FactoryUserRole.quality_inspector, inspectorPerms);

        // operator
        // V20261024_24 / #963 同因: 报工角色本职="读任务/上限/WIP + 写报工", 只写不读本职
        // 模块 → 所有 production/work_report GET 端点 403。production/work_report 升 read_write。
        Map<String, String> operatorPerms = new HashMap<>();
        operatorPerms.put("dashboard", "read");
        operatorPerms.put("production", "read_write");
        operatorPerms.put("work_report", "read_write");
        PERMISSION_MATRIX.put(FactoryUserRole.operator, operatorPerms);

        // yield_operator: ordinary report-work account, limited to production reporting.
        // V20261024_24 实测: production='w' 导致逐道报工 GET yield/limits/wip 全 403 (无法报工)。
        Map<String, String> yieldOperatorPerms = new HashMap<>();
        yieldOperatorPerms.put("dashboard", "read");
        yieldOperatorPerms.put("production", "read_write");
        yieldOperatorPerms.put("work_report", "read_write");
        PERMISSION_MATRIX.put(FactoryUserRole.yield_operator, yieldOperatorPerms);

        // warehouse_manager
        Map<String, String> warehouseManagerPerms = new HashMap<>();
        warehouseManagerPerms.put("dashboard", "read_write");
        warehouseManagerPerms.put("warehouse", "read_write");
        warehouseManagerPerms.put("production", "read");
        warehouseManagerPerms.put("scheduling", "read");
        warehouseManagerPerms.put("inventory", "read_write");
        warehouseManagerPerms.put("report", "read");
        warehouseManagerPerms.put("procurement", "read");
        warehouseManagerPerms.put("sales", "read");
        PERMISSION_MATRIX.put(FactoryUserRole.warehouse_manager, warehouseManagerPerms);

        // warehouse_worker
        // Issue: 扫码收货 403 (2026-06-17, F006). Same bug-class as #812: a role with
        // legacy "write" on its own module fails checkAction("read") AND
        // checkAction("read_write"), blocking every GET endpoint for that module.
        // 仓库员 must READ warehouse + inventory (扫码收货拿订单 / 出库 / 盘点 / 查库存),
        // not just write. The authoritative fix is the L1 DB migration
        // V20261024_22 (platform_role_permissions); this matrix entry is the
        // hardcoded fallback and is aligned for consistency.
        Map<String, String> warehouseWorkerPerms = new HashMap<>();
        warehouseWorkerPerms.put("dashboard", "read");
        warehouseWorkerPerms.put("warehouse", "read_write");
        warehouseWorkerPerms.put("inventory", "read_write");
        PERMISSION_MATRIX.put(FactoryUserRole.warehouse_worker, warehouseWorkerPerms);

        // hr_admin
        Map<String, String> hrPerms = new HashMap<>();
        hrPerms.put("dashboard", "read");
        hrPerms.put("hr", "read_write");
        PERMISSION_MATRIX.put(FactoryUserRole.hr_admin, hrPerms);

        // equipment_admin
        Map<String, String> equipmentPerms = new HashMap<>();
        equipmentPerms.put("dashboard", "read");
        equipmentPerms.put("equipment", "read_write");
        PERMISSION_MATRIX.put(FactoryUserRole.equipment_admin, equipmentPerms);

        // procurement_manager
        Map<String, String> procurementPerms = new HashMap<>();
        procurementPerms.put("dashboard", "read");
        procurementPerms.put("procurement", "read_write");
        procurementPerms.put("warehouse", "read");
        procurementPerms.put("production", "read");
        procurementPerms.put("finance", "read");
        procurementPerms.put("inventory", "read");
        procurementPerms.put("report", "read");
        PERMISSION_MATRIX.put(FactoryUserRole.procurement_manager, procurementPerms);

        // sales_manager
        Map<String, String> salesPerms = new HashMap<>();
        salesPerms.put("dashboard", "read");
        salesPerms.put("sales", "read_write");
        // 2026-08-21 owner 实测拍板: 销售只管销售 —— 砍掉 production / warehouse / finance
        // 三个只读。原话「对于销售来说, 他应该只有个人OA跟销售管理, 其他的应该没有任何信息」
        // (工作台 dashboard 保留)。⛔ analytics / report / rd 他没点名, 不替他决定。
        // ⚠️ 这里只是**镜像**: 真正的权威是 DB 表 platform_role_permissions,
        //    见迁移 V20261030_08。只改这儿 prod 不会变。
        // 2026-08-21 第二轮: 再砍 analytics —— owner「数据分析应该是最高权限,
        // 比如管理员或者老板这样子阶级的」。⛔ 只砍这一个角色, 另外 12 个持有者
        // 按他的说法多半也该收, 但那是 27 角色矩阵那一轮的事。见迁移 V20261030_09。
        salesPerms.put("report", "read");
        salesPerms.put("rd", "read_write");  // 销售驱动 RD 需求/样品
        salesPerms.put(APPROVAL_BOM_PRICE_ADJUSTMENT, "read_write");   // 改动前经 rd:read_write 能批
        PERMISSION_MATRIX.put(FactoryUserRole.sales_manager, salesPerms);

        // operations_coordinator: 只写运营协调单；其它业务模块只读，不获得库存/订单/生产执行权。
        Map<String, String> operationsPerms = new HashMap<>();
        operationsPerms.put("dashboard", "read");
        operationsPerms.put("operations", "read_write");
        operationsPerms.put("warehouse", "read");
        operationsPerms.put("inventory", "read");
        operationsPerms.put("production", "read");
        operationsPerms.put("procurement", "read");
        operationsPerms.put("sales", "read");
        operationsPerms.put("analytics", "read");
        operationsPerms.put("report", "read");
        PERMISSION_MATRIX.put(FactoryUserRole.operations_coordinator, operationsPerms);

        // finance_manager: 财务主管 - SmartBI完整权限（含上传Excel）
        Map<String, String> financePerms = new HashMap<>();
        financePerms.put("dashboard", "read");
        financePerms.put("finance", "read_write");
        financePerms.put("batch_cost_analysis", "read");
        financePerms.put("production", "read");
        financePerms.put("procurement", "read");
        financePerms.put("sales", "read");
        financePerms.put("analytics", "read_write");  // SmartBI 完整权限
        financePerms.put("report", "read");
        financePerms.put("rd", "read");  // 定价参考
        // 盘点差异审批默认 (旧名单: finance_manager / factory_super_admin / platform_admin)
        financePerms.put(APPROVAL_STOCKTAKE, "read_write");
        financePerms.put(APPROVAL_BOM_PRICE_ADJUSTMENT, "read_write");
        PERMISSION_MATRIX.put(FactoryUserRole.finance_manager, financePerms);

        // viewer: 所有模块只读
        Map<String, String> viewerPerms = new HashMap<>();
        ALL_MODULES.stream()
                .filter(m -> !m.equals("system") && !m.equals("batch_cost_analysis"))
                .forEach(m -> viewerPerms.put(m, "read"));
        PERMISSION_MATRIX.put(FactoryUserRole.viewer, viewerPerms);

        // 向后兼容的角色
        PERMISSION_MATRIX.put(FactoryUserRole.permission_admin, superAdminPerms);
        PERMISSION_MATRIX.put(FactoryUserRole.department_admin, dispatcherPerms);

        // unactivated: 无权限
        PERMISSION_MATRIX.put(FactoryUserRole.unactivated, new HashMap<>());
    }

    /**
     * 角色白名单 — 允许查看金额/价格字段 ({@code procurement:price:view}).
     *
     * <p>PR #415 RBAC audit verdict 🔴 RED 修复 (2026-05-12): 仓库管理员/质检员/操作员
     * 等不需要查看价格的角色, 被 {@link com.cretas.aims.security.PriceFieldResponseAdvice}
     * 后端剥离 totalAmount / unitPrice / costUnitPrice 等字段.
     *
     * <p>白名单角色: factory_super_admin / platform_admin / procurement_manager /
     * finance_manager / sales_manager / dispatcher / production_manager.
     * 其余角色一律不可见.
     */
    private static final Set<FactoryUserRole> PRICE_VIEW_ROLES = Set.of(
            FactoryUserRole.factory_super_admin,
            FactoryUserRole.platform_admin,
            FactoryUserRole.procurement_manager,
            FactoryUserRole.finance_manager,
            FactoryUserRole.sales_manager,
            // 调度员 / 生产主管 需协调成本预算
            FactoryUserRole.dispatcher,
            FactoryUserRole.production_manager,
            // 向后兼容
            FactoryUserRole.permission_admin,
            FactoryUserRole.department_admin
    );

    /** 价格查看权限代码 (与 PriceFieldResponseAdvice.PRICE_VIEW_PERMISSION 一致). */
    private static final String PRICE_VIEW_PERMISSION = "procurement:price:view";

    /**
     * 角色白名单 — 允许改写「标准出成率」({@code bom_recipes.overall_yield_rate}, 2026-09-05).
     *
     * <p><b>为什么不复用 {@code production:read_write}</b>: 实测那个权限
     * <b>9 个角色</b>都有 —— dispatcher / production_manager / production_clerk /
     * workshop_supervisor / team_leader / group_leader / <b>operator</b> /
     * <b>yield_operator</b> / department_admin。即「车间任何一个报工账号都能改标准」。
     * 而标准出成率是报价、备料、成本对账共同的基准线, owner 的要求是
     * 「只能人为改, 而且只有指定的人能改」。
     *
     * <p>⚠️ 与本类里 {@code hr:self_wage:view} <b>故意不设白名单</b>的理由正好相反, 两者要一起读:
     * 那里漏掉一个角色的症状是「某个岗位看不到自己工资」——<b>看不到的人不会来报 bug</b>;
     * 这里放宽一个角色的症状是「标准被人悄悄改了」——<b>改动同样没人会来报</b>, 但它会污染
     * 所有下游的备料与成本对账。⇒ 收紧的代价是有人来要权限(可见、好补),
     * 放宽的代价是基准线静默漂移(不可见)。两害相权取可见的那个。
     *
     * <p>今天名单里只有超管: {@code platform_admin} / {@code factory_super_admin}
     * 在 {@link #hasPermission} 的超管分支已经放行, 这里显式列出是为了让「谁能改」
     * 在一处读得到, ⛔ 不要让读者去别处拼。要放开给生产经理等角色, 在这里加一行即可。
     */
    private static final Set<FactoryUserRole> YIELD_STANDARD_WRITE_ROLES = Set.of(
            FactoryUserRole.factory_super_admin,
            FactoryUserRole.platform_admin
    );

    /** 标准出成率改写权限代码 (与 BomController#recalculateApply 上的 @RequirePermission 一致). */
    public static final String YIELD_STANDARD_WRITE_PERMISSION = "bom:yield_standard:write";

    /**
     * 角色白名单 — 允许查看财务待审采购单 (Issue #736 fix, 2026-05-17).
     *
     * <p>{@code /procurement/finance-review} 列表暴露 PENDING_FINANCE_REVIEW 状态的采购订单，
     * 含供应商名、总金额、价格异常告警等业务敏感数据。viewer 角色虽然有 procurement:read,
     * 但本不该看到这个工作流, 必须显式 deny.
     *
     * <p>白名单: factory_super_admin / platform_admin (兜底) / procurement_manager (流程发起方) /
     * finance_manager (审核执行方) / dispatcher (协调). 其余一律不可见.
     */
    private static final Set<FactoryUserRole> FINANCE_REVIEW_VIEW_ROLES = Set.of(
            FactoryUserRole.factory_super_admin,
            FactoryUserRole.platform_admin,
            FactoryUserRole.procurement_manager,
            FactoryUserRole.finance_manager,
            FactoryUserRole.dispatcher,
            // 向后兼容
            FactoryUserRole.permission_admin,
            FactoryUserRole.department_admin
    );

    /**
     * 角色码能否查看「待财务审核」的销售单 / 采购单 —— 与 {@link #FINANCE_REVIEW_VIEW_PERMISSION} 同一份白名单。
     * 给不经过 controller 的入口 (AI 工具) 用: controller 的这道二次拦截在工具路径上不运行。
     */
    public static boolean canViewFinanceReview(String roleCode) {
        if (roleCode == null || roleCode.isBlank()) {
            return false;
        }
        try {
            return FINANCE_REVIEW_VIEW_ROLES.contains(FactoryUserRole.valueOf(roleCode.trim()));
        } catch (IllegalArgumentException unknownRole) {
            return false;
        }
    }

    /** 财务待审采购单查看权限代码 (Issue #736). */
    public static final String FINANCE_REVIEW_VIEW_PERMISSION = "procurement:finance_review:view";

    @Override
    public boolean hasPermission(User user, String permissionCode) {
        return hasPermission(user, permissionCode, true);
    }

    private boolean hasPermission(User user, String permissionCode, boolean useCache) {
        return hasPermission(user, permissionCode, useCache, false);
    }

    private boolean hasPermission(User user, String permissionCode, boolean useCache, boolean refreshConfig) {
        if (user == null || permissionCode == null || permissionCode.isEmpty()) {
            return false;
        }

        FactoryUserRole role = user.getRoleEnum();
        if (role == null || role == FactoryUserRole.unactivated) {
            return false;
        }
        if (isRetiredRestaurantRole(role)) {
            return false;
        }
        if (isRetiredRestaurantPermission(permissionCode)) {
            return false;
        }

        // 超级管理员拥有所有权限
        if (role == FactoryUserRole.factory_super_admin || role == FactoryUserRole.platform_admin) {
            return true;
        }

        if (LEGACY_IMPORT_PERMISSION.equals(permissionCode)) {
            return false;
        }

        // 可配置默认岗位的权限码 (原料类型维护 / 报损审批 / 信用特批): 厂长恒有, 其余按工厂阈值里的岗位名单。
        // SEC-PERSON-GRANT-1202: 或者本人在本厂的按人授权名单里 (只在带 user 的路径; 探针账号没有 id, 不看名单)。
        if (CONFIGURABLE_PERMISSIONS.containsKey(permissionCode)) {
            return roleInConfiguredList(user.getFactoryId(), role, permissionCode)
                    || personallyGranted(user, permissionCode);
        }

        // procurement:price:view — 价格字段查看权限 (PR #415 Option B) 已并入上面的 CONFIGURABLE_PERMISSIONS (B382):
        // 工厂配置 (factory_thresholds) 决定, PRICE_VIEW_ROLES 只当「没配置」时的默认名单。

        // bom:yield_standard:write — 改写标准出成率 (2026-09-05 owner 裁定「标准只能人改」).
        // 同样走独立白名单: production:read_write 有 9 个角色 (含 operator / yield_operator),
        // 用它当门等于没有门。理由与名单见 YIELD_STANDARD_WRITE_ROLES 的注释。
        if (YIELD_STANDARD_WRITE_PERMISSION.equals(permissionCode)) {
            return YIELD_STANDARD_WRITE_ROLES.contains(role);
        }

        // procurement:finance_review:view — 财务待审采购单查看 (Issue #736 fix).
        // 走独立角色白名单, viewer 不在内 (修复 P0 RBAC bypass).
        if (FINANCE_REVIEW_VIEW_PERMISSION.equals(permissionCode)) {
            return FINANCE_REVIEW_VIEW_ROLES.contains(role);
        }

        // hr:self_wage:view — 只读**本人**工资 (RN「我的工资」屏, 2026-08-25).
        //
        // ⛔ 这里故意**不设角色白名单**: 车间工人 / 仓库员 / 质检员 都可能是计件或计时工资,
        //    每个人都该看得到自己那一份。白名单只会漏掉角色, 漏掉的症状是「某个岗位看不到自己工资」,
        //    而看不到的人不会来报 bug, 他只会继续去财务那里扯皮 —— 正是这个功能要消灭的东西。
        //
        // 不越权的保证**不在这个码上**, 在消费它的 controller 上:
        // MyWageController 的每个端点都从 token 推导 workerId, 不接受任何 workerId 入参。
        // 见 MyWageControllerSelfScopeTest —— 那条测试才是防越权的判据。
        //
        // ⚠️ 上面已经 return 掉 role == null / unactivated, 所以到这里的一定是已激活账号。
        if (SELF_WAGE_VIEW_PERMISSION.equals(permissionCode)) {
            return true;
        }
        if (LEAVE_SUBMIT_SELF_PERMISSION.equals(permissionCode)) {
            return com.cretas.aims.service.intent.FrontlineAiWriteGrantService.isFrontline(role.name());
        }

        // 解析权限代码 (格式: module:action)
        String[] parts = permissionCode.split(":");
        if (parts.length != 2) {
            return false;
        }
        String module = parts[0];
        String action = parts[1];

        if (!useCache) return resolveUserModulePermission(user, role, module, action, refreshConfig);

        // 缓存查询 (5min TTL)
        // 岗位也进缓存键: 无 id 的探针账号 (roleHasPermission) 只靠岗位区分, 不带岗位会把 A 岗位的答案发给 B 岗位
        String cacheKey = (user.getId() == null ? "0" : user.getId())
            + ":" + permissionCode
            + ":" + (user.getFactoryId() == null ? "" : user.getFactoryId())
            + ":" + role.name();
        long now = System.currentTimeMillis();
        long[] exp = resolveCache.get(cacheKey);
        if (exp != null && exp[0] > now) {
            Boolean cached = resolveResult.get(cacheKey);
            if (cached != null) return cached;
        }

        boolean result = resolveUserModulePermission(user, role, module, action, false);
        resolveCache.put(cacheKey, new long[]{now + CACHE_TTL_MS});
        resolveResult.put(cacheKey, result);
        return result;
    }

    private boolean resolveUserModulePermission(User user, FactoryUserRole role, String module, String action,
                                                boolean refreshConfig) {
        // 按 L2 → L1 → hardcoded fallback 顺序解析 permission level —— 唯一的一份链, 登录响应
        // modulePermissions (resolveModuleLevels) 也走它, ⛔ 不要在别处再抄一遍这三步。
        // A fresh authorization read must distinguish a successful empty result from an
        // unavailable repository.  Only successful empty rows may reach the hardcoded fallback.
        String permType = resolveEffectiveLevel(user.getFactoryId(), role, module, null, true, refreshConfig);
        // 审批码的默认授权要看前提 / 来源模块的<b>个人</b>有效级别 (#1580 权限独立审查 2): 岗位级的链不含个人覆盖
        if (employeeModulePermissions != null && APPROVAL_MODULES.contains(module)
                && !approvalExplicitlyConfigured(user.getFactoryId(), role, module, refreshConfig)) {
            permType = approvalDefaultLevel(role, module, source -> applyEmployeePermission(user, source,
                    resolveEffectiveLevel(user.getFactoryId(), role, source, null, true, refreshConfig),
                    refreshConfig));
        }
        if (employeeModulePermissions != null) {
            permType = applyEmployeePermission(user, module, permType, refreshConfig);
        }

        return checkAction(permType, action);
    }

    private String applyEmployeePermission(User user, String module, String baseLevel, boolean refreshConfig) {
        return refreshConfig ? employeeModulePermissions.apply(user, module, baseLevel, true)
                : employeeModulePermissions.apply(user, module, baseLevel);
    }

    @Override
    // AI previews have no outer transaction. Keep the config queries and refreshes on one EntityManager.
    @Transactional(readOnly = true)
    public boolean hasFreshPermission(User user, String permissionCode) {
        return hasPermission(user, permissionCode, false, true);
    }

    @Override
    public boolean hasFreshFinanceRead(User user) {
        return hasPermission(user, FINANCE_READ_PERMISSION, false);
    }

    /** 可配置岗位的权限码 → (阈值 key, 默认岗位名单, 逗号分隔)。厂长另有恒放行分支, 不必写进默认名单。 */
    private record ConfigurablePermission(String thresholdKey, String defaultRoles) {
    }

    private static final Map<String, ConfigurablePermission> CONFIGURABLE_PERMISSIONS = Map.ofEntries(
            Map.entry(MATERIAL_TYPE_MAINTAIN_PERMISSION, new ConfigurablePermission(
                    com.cretas.aims.service.canvas.ThresholdKeys.INVENTORY_PERMISSION_MATERIAL_TYPE_MAINTAIN,
                    "warehouse_manager")),
            Map.entry(WASTAGE_APPROVE_PERMISSION, new ConfigurablePermission(
                    com.cretas.aims.service.canvas.ThresholdKeys.INVENTORY_PERMISSION_WASTAGE_APPROVE, "")),
            Map.entry(CREDIT_OVERRIDE_PERMISSION, new ConfigurablePermission(
                    com.cretas.aims.service.canvas.ThresholdKeys.CREDIT_PERMISSION_OVERRIDE, "")),
            Map.entry(PAYMENT_DISBURSE_PERMISSION, new ConfigurablePermission(
                    com.cretas.aims.service.canvas.ThresholdKeys.FINANCE_PERMISSION_PAYMENT_DISBURSE, "cashier")),
            Map.entry(STATEMENT_AMOUNT_VIEW_PERMISSION, new ConfigurablePermission(
                    com.cretas.aims.service.canvas.ThresholdKeys.FINANCE_PERMISSION_STATEMENT_AMOUNT_VIEW,
                    "finance_manager,dispatcher,department_admin")),
            Map.entry(AR_AP_AMOUNT_VIEW_PERMISSION, new ConfigurablePermission(
                    com.cretas.aims.service.canvas.ThresholdKeys.FINANCE_PERMISSION_AR_AP_AMOUNT_VIEW,
                    "sales_manager,procurement_manager,cashier")),
            Map.entry(DISPOSAL_APPROVE_PERMISSION, new ConfigurablePermission(
                    com.cretas.aims.service.canvas.ThresholdKeys.INVENTORY_PERMISSION_DISPOSAL_APPROVE,
                    "finance_manager")),
            Map.entry(SALES_ORDER_CANCEL_APPROVED_PERMISSION, new ConfigurablePermission(
                    com.cretas.aims.service.canvas.ThresholdKeys.SALES_PERMISSION_CANCEL_APPROVED_ORDER, "")),
            Map.entry(SOURCE_INDIVIDUAL_UNLINK_CONSUMED_PERMISSION, new ConfigurablePermission(
                    com.cretas.aims.service.canvas.ThresholdKeys.INVENTORY_PERMISSION_SOURCE_INDIVIDUAL_UNLINK_CONSUMED,
                    "warehouse_manager")),
            // B765: 两个独立名单只共享未配置时的旧默认岗位。
            Map.entry(com.cretas.aims.security.PriceSensitive.SALES, new ConfigurablePermission(
                    com.cretas.aims.service.canvas.ThresholdKeys.SALES_PERMISSION_AMOUNT_VIEW,
                    PRICE_VIEW_ROLES.stream().map(Enum::name).sorted()
                            .collect(java.util.stream.Collectors.joining(",")))),
            Map.entry(PRICE_VIEW_PERMISSION, new ConfigurablePermission(
                    com.cretas.aims.service.canvas.ThresholdKeys.PROCUREMENT_PERMISSION_PRICE_VIEW,
                    PRICE_VIEW_ROLES.stream().map(Enum::name).sorted()
                            .collect(java.util.stream.Collectors.joining(",")))),
            Map.entry("procurement:purchase_price:view", new ConfigurablePermission(
                    com.cretas.aims.service.canvas.ThresholdKeys.PROCUREMENT_PERMISSION_PURCHASE_PRICE_VIEW,
                    "procurement_manager,finance_manager,sales_manager,dispatcher,production_manager,department_admin,permission_admin")),
            // SEC-PERSON-GRANT-1202 (Steve 12-01 Q2/Q3): 默认只有厂长 (空名单), 可按岗位或按人放开
            Map.entry(CUSTOMER_NAME_VIEW_ALL_PERMISSION, new ConfigurablePermission(
                    com.cretas.aims.service.canvas.ThresholdKeys.SALES_PERMISSION_CUSTOMER_NAME_VIEW_ALL, "")),
            Map.entry(SHIPMENT_PENDING_VIEW_ALL_PERMISSION, new ConfigurablePermission(
                    com.cretas.aims.service.canvas.ThresholdKeys.SALES_PERMISSION_SHIPMENT_PENDING_VIEW_ALL, "")));

    /**
     * SEC-PERSON-GRANT-1202: 本人是否在本厂该码的按人授权名单里 (阈值 key = 岗位名单 key + "_users", 逗号分隔 user id)。
     *
     * <ul>
     *   <li>只认<b>本厂自己的一行</b>: 解析器会回落全局 '*' 行, 名单不许跨厂继承, 所以行的 factoryId 必须等于本厂。</li>
     *   <li>只认 users.factory_id = 本厂的 id: 命中名单后再按 (id, 本厂) 查一次账号; 串厂 id 读到也不算。</li>
     *   <li>名单为空 / 没配置 / 读不到 / 没有 id (探针账号) ⇒ false, 判定与改动前逐字一致。</li>
     * </ul>
     */
    private boolean personallyGranted(User user, String permissionCode) {
        Long userId = user.getId();
        String factoryId = user.getFactoryId();
        if (userId == null || factoryId == null || thresholdResolver == null || userRepository == null) {
            return false;
        }
        String grantKey = com.cretas.aims.service.canvas.ThresholdKeys.personalGrantKey(
                CONFIGURABLE_PERMISSIONS.get(permissionCode).thresholdKey());
        if (grantKey == null) {
            return false;
        }
        try {
            String raw = thresholdResolver.resolve(factoryId, grantKey)
                    .filter(row -> factoryId.equals(row.getFactoryId()))
                    .map(com.cretas.aims.entity.canvas.FactoryThreshold::getThresholdValue)
                    .orElse(null);
            if (raw == null || !parseUserIds(raw).contains(userId)) {
                return false;
            }
            return userRepository.findByIdAndFactoryId(userId, factoryId)
                    .filter(found -> userId.equals(found.getId()) && factoryId.equals(found.getFactoryId()))
                    .isPresent();
        } catch (RuntimeException unreadable) {
            log.warn("按人授权名单读取失败, 按未授权处理: factory={}, code={}", factoryId, permissionCode);
            return false;
        }
    }

    /** 名单值 → user id 集合; 非数字的项忽略 (写入口已拒绝, 这里只防手改库)。 */
    public static Set<Long> parseUserIds(String raw) {
        Set<Long> ids = new LinkedHashSet<>();
        if (raw == null) {
            return ids;
        }
        for (String token : raw.split(",")) {
            String t = token.trim();
            if (t.isEmpty()) {
                continue;
            }
            try {
                ids.add(Long.valueOf(t));
            } catch (NumberFormatException ignored) {
                // skip
            }
        }
        return ids;
    }

    /** 码 → 它的按人授权名单 key; 不可配置或不开放按人授权返回 null。 */
    public static String personalGrantKeyOf(String permissionCode) {
        ConfigurablePermission cfg = permissionCode == null ? null : CONFIGURABLE_PERMISSIONS.get(permissionCode);
        return cfg == null ? null : com.cretas.aims.service.canvas.ThresholdKeys.personalGrantKey(cfg.thresholdKey());
    }

    /** 按人授权名单 key → 码; 不是名单 key 返回 null。 */
    public static String permissionCodeOfPersonalGrantKey(String grantKey) {
        String roleListKey = com.cretas.aims.service.canvas.ThresholdKeys.roleListKeyOfPersonalGrant(grantKey);
        if (roleListKey == null) {
            return null;
        }
        for (Map.Entry<String, ConfigurablePermission> e : CONFIGURABLE_PERMISSIONS.entrySet()) {
            if (roleListKey.equals(e.getValue().thresholdKey())) {
                return e.getKey();
            }
        }
        return null;
    }

    /** 用户路径与角色路径共用的唯一判定: 厂长恒有; 其余角色在配置名单 (或默认名单) 里才有。 */
    private boolean roleInConfiguredList(String factoryId, FactoryUserRole role, String permissionCode) {
        if (role == FactoryUserRole.factory_super_admin || role == FactoryUserRole.platform_admin) {
            return true;
        }
        if (role == FactoryUserRole.unactivated || isRetiredRestaurantRole(role)) {
            return false;
        }
        ConfigurablePermission cfg = CONFIGURABLE_PERMISSIONS.get(permissionCode);
        String raw = cfg.defaultRoles();
        if (thresholdResolver != null && factoryId != null) {
            String configured = thresholdResolver.getString(factoryId, cfg.thresholdKey(), null);
            if (configured != null) {
                raw = configured; // 配成空串 = 明确「只有厂长」
            }
        }
        for (String code : raw.split(",")) {
            if (code.trim().equalsIgnoreCase(role.name())) {
                return true;
            }
        }
        return false;
    }

    @Override
    public boolean roleHasPermission(String factoryId, String roleCode, String permissionCode) {
        if (permissionCode == null || roleCode == null || roleCode.isBlank()) {
            return false;
        }
        final FactoryUserRole probeRole;
        try {
            probeRole = FactoryUserRole.valueOf(roleCode.trim().toLowerCase());
        } catch (IllegalArgumentException unknownRole) {
            return false;
        }
        // 用一个没有 id 的探针账号走 hasPermission 的同一条链: 不叠加个人覆盖 (overrides 对空 id 返回空)。
        // 只覆写读取方法, 不写 User 的角色字段 (不是「写用户角色」的路径)。
        User probe = new User() {
            @Override
            public FactoryUserRole getRoleEnum() {
                return probeRole;
            }

            @Override
            public String getFactoryId() {
                return factoryId;
            }

            @Override
            public String getRoleCode() {
                return probeRole.name();
            }
        };
        return hasPermission(probe, permissionCode);
    }

    @Override
    public boolean roleHasConfiguredPermission(String factoryId, String roleCode, String permissionCode) {
        if (permissionCode == null || roleCode == null || !CONFIGURABLE_PERMISSIONS.containsKey(permissionCode)) {
            return false;
        }
        FactoryUserRole role;
        try {
            role = FactoryUserRole.valueOf(roleCode.trim().toLowerCase());
        } catch (IllegalArgumentException unknownRole) {
            return false;
        }
        return roleInConfiguredList(factoryId, role, permissionCode);
    }

    @Override
    public boolean hasConfiguredPermission(User user, String permissionCode,
                                           java.util.Set<String> fallbackRoleCodes) {
        if (user == null || permissionCode == null) {
            return false;
        }
        FactoryUserRole role = user.getRoleEnum();
        if (role == null || role == FactoryUserRole.unactivated) {
            return false;
        }
        if (isRetiredRestaurantRole(role)) {
            return false;
        }
        if (isRetiredRestaurantPermission(permissionCode)) {
            return false;
        }
        if (role == FactoryUserRole.factory_super_admin || role == FactoryUserRole.platform_admin) {
            return true;
        }
        String[] parts = permissionCode.split(":");
        if (parts.length != 2) {
            return false;
        }
        // 与 hasPermission 同一条 L2 → L1 链, 只是去掉第三层硬编码兜底:
        // 兜底矩阵给了 warehouse_manager / dispatcher / production_manager 等采购读,
        // 而 PR #415 有意不让他们看采购价 —— 「没配置」不能被翻译成「兜底说可以」。
        String level = null;
        if (user.getFactoryId() != null) {
            level = resolveLayer2(user.getFactoryId(), role.name(), parts[0], true);
        }
        if (level == null) {
            level = resolveLayer1(role.name(), parts[0], true);
        }
        if (employeeModulePermissions != null) {
            String personal = employeeModulePermissions.overrides(user).get(parts[0]);
            if (personal != null) return checkAction(personal, parts[1]);
        }
        if (level == null) {
            return fallbackRoleCodes != null && fallbackRoleCodes.contains(role.name());
        }
        return checkAction(level, parts[1]);
    }

    /**
     * L2 查询: factory_module_configs.role_module_override JSONB.
     * 返回 normalized level (rw/r/w/-) 或 null (未配置).
     */
    private String resolveLayer2(String factoryId, String roleCode, String moduleCode,
                                 boolean requireAvailable) {
        return resolveLayer2(factoryId, roleCode, moduleCode, requireAvailable, false);
    }

    private String resolveLayer2(String factoryId, String roleCode, String moduleCode,
                                 boolean requireAvailable, boolean refreshConfig) {
        if (factoryConfigRepo == null) {
            if (requireAvailable) {
                throw permissionConfigUnavailable(null);
            }
            return null;
        }
        try {
            List<FactoryModuleConfig> configs = factoryConfigRepo.findByFactoryIdAndConfigVersion(factoryId, 1);
            for (FactoryModuleConfig cfg : configs) {
                // The pre-lock HTTP checks may have loaded these rows through OSIV.
                if (refreshConfig) entityManager.refresh(cfg);
                Map<String, Map<String, String>> override = cfg.getRoleModuleOverride();
                if (override == null || override.isEmpty()) continue;
                Map<String, String> roleOverrides = override.get(roleCode);
                if (roleOverrides == null) continue;
                String level = roleOverrides.get(moduleCode);
                if (level != null) return normalizeLevel(level);
            }
        } catch (Exception e) {
            if (requireAvailable) {
                throw permissionConfigUnavailable(e);
            }
            log.warn("L2 override resolve failed for factory={}, role={}, module={}: {}",
                factoryId, roleCode, moduleCode, e.getMessage());
        }
        return null;
    }

    /** 超管在 {@link #resolveModuleLevels} 里的通配键: 任何模块都是 rw, 与 hasPermission 的超管分支同口径. */
    public static final String MODULE_LEVEL_WILDCARD = "*";

    @Override
    public Map<String, Map<String, String>> approvalGrants(String factoryId) {
        Map<String, Map<String, String>> out = new LinkedHashMap<>();
        for (String module : APPROVAL_MODULES) {
            Map<String, String> byRole = new LinkedHashMap<>();
            for (FactoryUserRole role : FactoryUserRole.values()) {
                if (role == FactoryUserRole.unactivated || role == FactoryUserRole.platform_admin
                        || isRetiredRestaurantRole(role)) {
                    continue;
                }
                if (role == FactoryUserRole.factory_super_admin) {
                    byRole.put(role.name(), "Y|ALWAYS");
                    continue;
                }
                String source;
                if (factoryId != null && resolveLayer2(factoryId, role.name(), module, true) != null) {
                    source = "FACTORY";
                } else if (resolveLayer1(role.name(), module, true) != null) {
                    source = "PLATFORM";
                } else {
                    source = "DEFAULT";
                }
                String level = resolveEffectiveLevel(factoryId, role, module, null, true);
                byRole.put(role.name(), (checkAction(level, "approve") ? "Y" : "N") + "|" + source);
            }
            out.put(module, byRole);
        }
        return out;
    }

    @Override
    public Map<String, String> resolveModuleLevels(User user) {
        if (user == null) {
            return Collections.emptyMap();
        }
        FactoryUserRole role = user.getRoleEnum();
        if (role == null || role == FactoryUserRole.unactivated) {
            return Collections.emptyMap();
        }
        if (isRetiredRestaurantRole(role)) {
            return Collections.emptyMap();
        }
        Set<String> explicitApprovals = new java.util.HashSet<>();
        Map<String, String> levels = resolveRoleModuleLevels(user.getFactoryId(), role, !isUnrestrictedRole(role),
                explicitApprovals);
        return filterRetiredRestaurantModules(overlayPersonalAndRecomputeApprovals(user, role, levels, explicitApprovals));
    }

    /**
     * 叠个人覆盖, 再按叠完的级别重算没有显式配置的审批码默认授权 (#1580 权限复核 1)。
     *
     * <p>审批码的默认授权依赖前提 / 来源模块 (production / quality / finance / sales) 的有效级别;
     * {@link #hasPermission} 按<b>个人</b>有效级别算, 这里的登录快照 / AI 工具闸用的快照必须同口径 ——
     * 否则某人的 production 被个人降成只读时, 按钮和 AI 闸显示能批而真实闸门拒绝 (个人升权时反过来)。
     * 只多读一次个人覆盖 (与原来 apply 读的是同一次), 不逐格查库 (登录有查询预算闸)。
     */
    private Map<String, String> overlayPersonalAndRecomputeApprovals(User user, FactoryUserRole role,
                                                                     Map<String, String> levels,
                                                                     Set<String> explicitApprovals) {
        if (employeeModulePermissions == null) {
            return levels;
        }
        // 保护岗位 (超管 / 平台 / 未激活) 返回空: 与 apply(user, levels) 同口径
        Map<String, String> personal = employeeModulePermissions.apply(user, Collections.emptyMap());
        Map<String, String> result = new LinkedHashMap<>(levels);
        result.putAll(personal);
        if (personal.isEmpty() || role == FactoryUserRole.factory_super_admin || role == FactoryUserRole.platform_admin) {
            return result;
        }
        for (String module : APPROVAL_MODULES) {
            if (explicitApprovals.contains(module) || personal.containsKey(module)) {
                continue;   // 显式配置 / 个人直接覆盖了审批码本身: 按那个值, 不重算
            }
            String level = normalizeLevel(approvalDefaultLevel(role, module, result::get));
            if (level == null) {
                result.remove(module);
            } else {
                result.put(module, level);
            }
        }
        return result;
    }

    @Override
    public List<String> knownModuleAxis() {
        Set<String> axis = new TreeSet<>(ALL_MODULES);
        axis.removeIf(PermissionServiceImpl::isRetiredRestaurantModule);
        if (platformRepo != null) {
            try {
                for (PlatformRolePermission row : platformRepo.findByDeletedAtIsNull()) {
                    if (row.getModuleCode() != null) {
                        if (!isRetiredRestaurantModule(row.getModuleCode())) axis.add(row.getModuleCode());
                    }
                }
            } catch (Exception e) {
                // ⛔ 不吞成「轴就是硬编码那份」就完事: 读数少了一截而调用方看不出来。
                //    实践上硬编码 ALL_MODULES 是 L1 非餐饮码的超集, 所以结果通常不变 —— 但那是实测, 不是保证。
                log.warn("L1 模块轴读取失败, 退回只用硬编码清单 (轴可能少了 L1 独有的码): {}", e.getMessage());
            }
        }
        return List.copyOf(axis);
    }

    @Override
    public Map<String, String> resolveRoleModuleLevels(String factoryId, FactoryUserRole role) {
        return resolveRoleModuleLevels(factoryId, role, !isUnrestrictedRole(role));
    }

    // Ordinary administrator snapshots enumerate available module names but do not derive
    // grants from those repositories. Strict tool authorization still requires a fresh snapshot.
    private boolean isUnrestrictedRole(FactoryUserRole role) {
        return role == FactoryUserRole.factory_super_admin || role == FactoryUserRole.platform_admin;
    }

    /** Retired restaurant roles remain enum values for historical row decoding, but never authorize. */
    private static boolean isRetiredRestaurantRole(FactoryUserRole role) {
        return role != null && role.name().startsWith("restaurant_");
    }

    private static boolean isRetiredRestaurantModule(String module) {
        return module != null && module.trim().toLowerCase(Locale.ROOT).startsWith("restaurant");
    }

    private static boolean isRetiredRestaurantPermission(String permissionCode) {
        int separator = permissionCode.indexOf(':');
        return isRetiredRestaurantModule(separator < 0 ? permissionCode : permissionCode.substring(0, separator));
    }

    private static Map<String, String> filterRetiredRestaurantModules(Map<String, String> levels) {
        if (levels == null) throw new BusinessException(503, "权限配置暂时无法读取，请稍后重试");
        if (levels.isEmpty()) return levels;
        Map<String, String> filtered = new LinkedHashMap<>(levels);
        filtered.keySet().removeIf(PermissionServiceImpl::isRetiredRestaurantModule);
        return filtered;
    }

    @Override
    public Map<String, String> resolveModuleLevelsForAuthorization(User user) {
        if (user == null) return Collections.emptyMap();
        if (isRetiredRestaurantRole(user.getRoleEnum())) return Collections.emptyMap();
        Set<String> explicitApprovals = new java.util.HashSet<>();
        Map<String, String> levels = resolveRoleModuleLevels(user.getFactoryId(), user.getRoleEnum(), true,
                explicitApprovals);
        return filterRetiredRestaurantModules(
                overlayPersonalAndRecomputeApprovals(user, user.getRoleEnum(), levels, explicitApprovals));
    }

    private Map<String, String> resolveRoleModuleLevels(
            String factoryId, FactoryUserRole role, boolean requireAvailable) {
        return resolveRoleModuleLevels(factoryId, role, requireAvailable, null);
    }

    /** @param explicitApprovalsOut 非空时收集「在 L2 / L1 显式配置过的审批码」(给个人覆盖后的重算用) */
    private Map<String, String> resolveRoleModuleLevels(
            String factoryId, FactoryUserRole role, boolean requireAvailable, Set<String> explicitApprovalsOut) {
        if (role == null || role == FactoryUserRole.unactivated || isRetiredRestaurantRole(role)) {
            return Collections.emptyMap();
        }

        // 预取 (#663 终审 follow-up): 登录一次只查 L2 一次 + L1 一次, 两张 map 传进唯一的解析链。
        // 之前每格重跑 L2 list 查询 + JSONB 反序列化 + L1 单行 ⇒ 一次登录 20+ 次往返。
        // ⚠️ 这两张 map 只是「同一张表的一次性快照」, 链的顺序仍然只写在 resolveEffectiveLevel 里;
        //    hasPermission 走的是同一个方法的 snapshot == null 分支 (逐格查, 有 5 分钟缓存)。
        LayerSnapshot snapshot = new LayerSnapshot(
                factoryId == null ? Collections.emptyMap() : layer2LevelsForRole(factoryId, role.name(), requireAvailable),
                layer1LevelsForRole(role.name(), requireAvailable));
        if (explicitApprovalsOut != null) {
            for (String module : APPROVAL_MODULES) {
                if (snapshot.l2().containsKey(module) || snapshot.l1().containsKey(module)) {
                    explicitApprovalsOut.add(module);
                }
            }
        }

        // 模块全集: 三层里任一层为该角色登记过的模块。owner 2026-09-06 已裁定「以 L1 模块码为准」(#675/#689),
        // 这里取并集是为了让硬编码兜底独有的格 (L1 无行) 也进登录响应, 不是在挑清单。
        Set<String> modules = new TreeSet<>();
        modules.addAll(snapshot.l2().keySet());
        modules.addAll(snapshot.l1().keySet());
        modules.addAll(PERMISSION_MATRIX.getOrDefault(role, Collections.emptyMap()).keySet());
        // 默认跟着 finance / sales 走的审批码不在任何一层登记, 也要进登录快照 (前端按它显示审批按钮)
        modules.addAll(APPROVAL_DEFAULT_FROM_MODULES.keySet());

        Map<String, String> levels = new LinkedHashMap<>();

        // 超管: hasPermission 对任何 permissionCode 都 return true —— 这里同样不看三层的值
        if (role == FactoryUserRole.factory_super_admin || role == FactoryUserRole.platform_admin) {
            levels.put(MODULE_LEVEL_WILDCARD, "rw");
            for (String module : modules) {
                if (isRetiredRestaurantModule(module)) continue;
                levels.put(module, "rw");
            }
            return levels;
        }

        for (String module : modules) {
            if (isRetiredRestaurantModule(module)) continue;
            String level = normalizeLevel(resolveEffectiveLevel(factoryId, role, module, snapshot, true));
            if (level == null) continue;
            levels.put(module, level);
        }
        return levels;
    }

    /**
     * 一次调用内的 L2 / L1 快照 (值已 normalize 成 rw/r/w/-)。只在 {@link #resolveModuleLevels} 里构造,
     * 作为 {@link #resolveEffectiveLevel} 的数据源替身 —— 它不决定顺序, 顺序只在那一个方法里。
     */
    private record LayerSnapshot(Map<String, String> l2, Map<String, String> l1) {}

    /** hasPermission 用的逐格版本: 每层各查一次 (外面有 5 分钟缓存)。 */
    private String resolveEffectiveLevel(String factoryId, FactoryUserRole role, String module) {
        return resolveEffectiveLevel(factoryId, role, module, null, true);
    }

    /**
     * 三层解析链的<b>唯一</b>实现: L2 工厂覆盖 → L1 platform_role_permissions → 硬编码兜底。
     * 返回 legacy 格式 (read_write/read/write/none) 或 null (三层都没有)。
     * {@link #hasPermission} 与 {@link #resolveModuleLevels} 都只调它 —— 两条路径不可能各漂各的。
     * ⚠️ 不含超管分支、不含特例权限码 (price:view 等)、不含缓存: 那些留在 hasPermission 里。
     *
     * @param factoryId L2 覆盖所属工厂; null = 没有工厂上下文, 直接从 L1 起算
     * @param snapshot 非 null 时 L2/L1 从快照取 (登录路径, 一次调用只查两次); null 时逐格查 (鉴权路径)
     */
    private String resolveEffectiveLevel(String factoryId, FactoryUserRole role, String module, LayerSnapshot snapshot) {
        return resolveEffectiveLevel(factoryId, role, module, snapshot, true);
    }

    private String resolveEffectiveLevel(String factoryId, FactoryUserRole role, String module,
                                         LayerSnapshot snapshot, boolean requireAvailable) {
        return resolveEffectiveLevel(factoryId, role, module, snapshot, requireAvailable, false);
    }

    private String resolveEffectiveLevel(String factoryId, FactoryUserRole role, String module,
                                         LayerSnapshot snapshot, boolean requireAvailable, boolean refreshConfig) {
        if (isRetiredRestaurantModule(module)) {
            return null;
        }
        if (isRetiredRestaurantRole(role)) {
            return null;
        }
        String permType = null;

        // L2: factory-level override
        if (factoryId != null) {
            permType = snapshot != null ? snapshot.l2().get(module)
                    : resolveLayer2(factoryId, role.name(), module, requireAvailable, refreshConfig);
        }

        // L1: platform global default (from DB, seeded by Flyway V20260419_01)
        if (permType == null) {
            permType = snapshot != null ? denormalizeLevel(snapshot.l1().get(module))
                    : resolveLayer1(role.name(), module, requireAvailable, refreshConfig);
        }

        // 审批码: L2 / L1 都没显式配置时用默认授权 (= 改动前的名单与模块门槛, 见 approvalDefaultLevel)
        if (permType == null && APPROVAL_MODULES.contains(module)) {
            return approvalDefaultLevel(role, module,
                    source -> resolveEffectiveLevel(factoryId, role, source, snapshot, requireAvailable, refreshConfig));
        }

        // Fallback: hardcoded PERMISSION_MATRIX (safety net)
        if (permType == null) {
            Map<String, String> rolePerms = PERMISSION_MATRIX.get(role);
            if (rolePerms != null) {
                permType = rolePerms.get(module);
            }
        }
        return permType;
    }

    /**
     * 审批码的默认授权 (没有 L2 / L1 显式配置时)。{@code sourceLevel} 给出某个模块对这个人的有效级别
     * (岗位级: L2 → L1 → 兜底矩阵; 鉴权路径另叠个人覆盖)。
     * <ul>
     *   <li>改价 / 退款: 跟原门槛模块走 —— finance (/ sales) 任一 read_write 即有;</li>
     *   <li>撤回 / 质检处置: 兜底矩阵里的默认岗位 <b>且</b> 前提模块 (production / quality) 有效级别为 read_write;</li>
     *   <li>盘点差异: 兜底矩阵里的默认岗位 (改动前没有模块前提)。</li>
     * </ul>
     */
    private String approvalDefaultLevel(FactoryUserRole role, String module,
                                        java.util.function.Function<String, String> sourceLevel) {
        if (APPROVAL_DEFAULT_FROM_MODULES.containsKey(module)) {
            for (String source : APPROVAL_DEFAULT_FROM_MODULES.get(module)) {
                if ("read_write".equals(denormalizeLevel(sourceLevel.apply(source)))) {
                    return "read_write";
                }
            }
            return null;
        }
        Map<String, String> rolePerms = PERMISSION_MATRIX.get(role);
        String granted = rolePerms == null ? null : rolePerms.get(module);
        if (granted == null) {
            return null;
        }
        String prerequisite = APPROVAL_DEFAULT_REQUIRES_MODULE.get(module);
        if (prerequisite != null && !"read_write".equals(denormalizeLevel(sourceLevel.apply(prerequisite)))) {
            return null;
        }
        List<String> anyOf = APPROVAL_DEFAULT_REQUIRES_ANY_MODULE.get(module);
        if (anyOf != null && anyOf.stream()
                .noneMatch(source -> "read_write".equals(denormalizeLevel(sourceLevel.apply(source))))) {
            return null;
        }
        return granted;
    }

    /** 审批码在本厂 (L2) 或平台 (L1) 有没有显式配置。 */
    private boolean approvalExplicitlyConfigured(String factoryId, FactoryUserRole role, String module,
                                                 boolean refreshConfig) {
        return (factoryId != null && resolveLayer2(factoryId, role.name(), module, true, refreshConfig) != null)
                || resolveLayer1(role.name(), module, true, refreshConfig) != null;
    }

    /** L1 该角色的全部有效行, 一次查询, 值 normalize 成 rw/r/w/-. 查询失败 → 空 map (与 resolveLayer1 的 null 同义). */
    private Map<String, String> layer1LevelsForRole(String roleCode, boolean requireAvailable) {
        if (platformRepo == null) {
            if (requireAvailable) throw permissionConfigUnavailable(null);
            return Collections.emptyMap();
        }
        try {
            Map<String, String> out = new HashMap<>();
            for (PlatformRolePermission row : platformRepo.findByRoleCodeAndDeletedAtIsNull(roleCode)) {
                if (row.getModuleCode() != null && row.getPermissionLevel() != null) {
                    out.put(row.getModuleCode(), normalizeLevel(row.getPermissionLevel()));
                }
            }
            return out;
        } catch (Exception e) {
            if (requireAvailable) throw permissionConfigUnavailable(e);
            log.warn("L1 list resolve failed for role={}: {}", roleCode, e.getMessage());
            return Collections.emptyMap();
        }
    }

    /** L2 该工厂对该角色的全部覆盖格, 一次查询; 与 resolveLayer2 同一数据源、同一「第一个配置命中」顺序 (putIfAbsent). */
    private Map<String, String> layer2LevelsForRole(String factoryId, String roleCode, boolean requireAvailable) {
        if (factoryConfigRepo == null) {
            if (requireAvailable) throw permissionConfigUnavailable(null);
            return Collections.emptyMap();
        }
        try {
            Map<String, String> out = new HashMap<>();
            List<FactoryModuleConfig> configs = factoryConfigRepo.findByFactoryIdAndConfigVersion(factoryId, 1);
            for (FactoryModuleConfig cfg : configs) {
                Map<String, Map<String, String>> override = cfg.getRoleModuleOverride();
                if (override == null || override.isEmpty()) continue;
                Map<String, String> roleOverrides = override.get(roleCode);
                if (roleOverrides == null) continue;
                for (Map.Entry<String, String> e : roleOverrides.entrySet()) {
                    if (e.getValue() != null) out.putIfAbsent(e.getKey(), normalizeLevel(e.getValue()));
                }
            }
            return out;
        } catch (Exception e) {
            if (requireAvailable) throw permissionConfigUnavailable(e);
            log.warn("L2 list resolve failed for factory={}, role={}: {}", factoryId, roleCode, e.getMessage());
            return Collections.emptyMap();
        }
    }

    /**
     * L1 查询: platform_role_permissions 表.
     * 返回 legacy-format level (read_write/read/write/none) 或 null.
     */
    private String resolveLayer1(String roleCode, String moduleCode, boolean requireAvailable) {
        return resolveLayer1(roleCode, moduleCode, requireAvailable, false);
    }

    private String resolveLayer1(String roleCode, String moduleCode, boolean requireAvailable, boolean refreshConfig) {
        if (platformRepo == null) {
            if (requireAvailable) {
                throw permissionConfigUnavailable(null);
            }
            return null;
        }
        try {
            return platformRepo.findByRoleCodeAndModuleCodeAndDeletedAtIsNull(roleCode, moduleCode)
                .map(row -> {
                    if (refreshConfig) entityManager.refresh(row);
                    return row;
                })
                .map(PlatformRolePermission::getPermissionLevel)
                .map(this::denormalizeLevel)  // DB 存 rw/r/w/-, checkAction 用 legacy format
                .orElse(null);
        } catch (Exception e) {
            if (requireAvailable) {
                throw permissionConfigUnavailable(e);
            }
            log.warn("L1 resolve failed for role={}, module={}: {}", roleCode, moduleCode, e.getMessage());
            return null;
        }
    }

    private BusinessException permissionConfigUnavailable(Exception cause) {
        return cause == null
                ? new BusinessException(503, PERMISSION_AVAILABILITY_MESSAGE)
                : new BusinessException(503, PERMISSION_AVAILABILITY_MESSAGE, cause);
    }

    /**
     * Normalize legacy level (read_write/read/write/none) → new (rw/r/w/-).
     */
    private String normalizeLevel(String level) {
        if (level == null) return null;
        switch (level) {
            case "read_write": return "rw";
            case "read": return "r";
            case "write": return "w";
            case "none": return "-";
            default: return level;  // already normalized (rw/r/w/-)
        }
    }

    /**
     * Denormalize new level (rw/r/w/-) → legacy (read_write/read/write/none)
     * 用于与现有 checkAction 签名兼容.
     */
    private String denormalizeLevel(String level) {
        if (level == null) return null;
        switch (level) {
            case "rw": return "read_write";
            case "r": return "read";
            case "w": return "write";
            case "-": return "none";
            default: return level;  // already legacy
        }
    }

    /**
     * 基于 permType 和 action 判断是否允许.
     * permType 格式: read_write/read/write/none (legacy).
     */
    private boolean checkAction(String permType, String action) {
        permType = denormalizeLevel(permType);
        if (permType == null || permType.equals("none") || permType.equals("-")) {
            return false;
        }

        // 检查操作权限
        switch (action) {
            case "read":
                return permType.contains("read");
            case "write":
                return permType.contains("write");
            case "create":
                // 创建/提交：需要写权限（write 或 read_write）
                return permType.contains("write");
            case "approve":
                // 审批：需要完整读写权限（仅 read_write）
                return permType.equals("read_write");
            case "read_write":
                // 明确要求完整读写权限
                return permType.equals("read_write");
            case "*":
                return true;
            default:
                return permType.equals("read_write");
        }
    }

    @Override
    public boolean hasAnyPermission(User user, String... permissionCodes) {
        if (permissionCodes == null || permissionCodes.length == 0) {
            return false;
        }
        for (String code : permissionCodes) {
            if (hasPermission(user, code)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public boolean hasAllPermissions(User user, String... permissionCodes) {
        if (permissionCodes == null || permissionCodes.length == 0) {
            return false;
        }
        for (String code : permissionCodes) {
            if (!hasPermission(user, code)) {
                return false;
            }
        }
        return true;
    }

    @Override
    public Set<String> getUserPermissions(User user) {
        Set<String> permissions = new HashSet<>();
        if (user == null) {
            return permissions;
        }

        FactoryUserRole role = user.getRoleEnum();
        if (role == null) {
            return permissions;
        }

        Map<String, String> rolePerms = PERMISSION_MATRIX.get(role);
        if (rolePerms == null) {
            return permissions;
        }

        for (Map.Entry<String, String> entry : rolePerms.entrySet()) {
            String module = entry.getKey();
            String permType = entry.getValue();

            if (permType.contains("read")) {
                permissions.add(module + ":read");
            }
            if (permType.contains("write")) {
                permissions.add(module + ":write");
            }
        }

        return permissions;
    }

    @Override
    public List<String> getAccessibleModules(User user) {
        if (user == null) {
            return Collections.emptyList();
        }

        FactoryUserRole role = user.getRoleEnum();
        if (role == null) {
            return Collections.emptyList();
        }

        Map<String, String> rolePerms = PERMISSION_MATRIX.get(role);
        if (rolePerms == null) {
            return Collections.emptyList();
        }

        return rolePerms.entrySet().stream()
                .filter(e -> !e.getValue().equals("none"))
                .map(Map.Entry::getKey)
                .collect(Collectors.toList());
    }

    @Override
    public boolean canAccessModule(User user, String module) {
        if (user == null || module == null) {
            return false;
        }
        if (isRetiredRestaurantModule(module)) {
            return false;
        }

        FactoryUserRole role = user.getRoleEnum();
        if (role == null || role == FactoryUserRole.unactivated) {
            return false;
        }

        if (role == FactoryUserRole.factory_super_admin) {
            return true;
        }

        Map<String, String> rolePerms = PERMISSION_MATRIX.get(role);
        if (rolePerms == null) {
            return false;
        }

        String permType = rolePerms.get(module);
        return permType != null && !permType.equals("none");
    }

    @Override
    public boolean canManageUser(User manager, User target) {
        if (manager == null || target == null) {
            return false;
        }
        return manager.canManage(target);
    }

    @Override
    public boolean canAccessFactory(User user, String factoryId) {
        if (user == null || factoryId == null) {
            return false;
        }

        // 用户只能访问自己所属工厂的数据
        return factoryId.equals(user.getFactoryId());
    }

    @Override
    public boolean matchPermission(String pattern, String permission) {
        if (pattern == null || permission == null) {
            return false;
        }

        // 完全匹配
        if (pattern.equals(permission)) {
            return true;
        }

        // 通配符匹配
        if (pattern.equals("*") || pattern.equals("*:*")) {
            return true;
        }

        String[] patternParts = pattern.split(":");
        String[] permParts = permission.split(":");

        if (patternParts.length != 2 || permParts.length != 2) {
            return false;
        }

        boolean moduleMatch = patternParts[0].equals("*") || patternParts[0].equals(permParts[0]);
        boolean actionMatch = patternParts[1].equals("*") || patternParts[1].equals(permParts[1]);

        return moduleMatch && actionMatch;
    }

    @Override
    public Set<String> getRolePermissions(FactoryUserRole role) {
        Set<String> permissions = new HashSet<>();
        if (role == null) {
            return permissions;
        }

        Map<String, String> rolePerms = PERMISSION_MATRIX.get(role);
        if (rolePerms == null) {
            return permissions;
        }

        for (Map.Entry<String, String> entry : rolePerms.entrySet()) {
            String module = entry.getKey();
            String permType = entry.getValue();

            if (permType.contains("read")) {
                permissions.add(module + ":read");
            }
            if (permType.contains("write")) {
                permissions.add(module + ":write");
            }
        }

        return permissions;
    }
}
