package com.cretas.aims.ai.tool.gateway.descriptor;

import com.cretas.aims.ai.tool.ToolExecutor;
import com.cretas.aims.ai.tool.impl.purchase.PurchaseGrantExecuteTool;
import com.cretas.aims.ai.tool.gateway.DescriptorProvenance;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.error.YAMLException;

import java.io.StringReader;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ToolDescriptorCatalogTest {

    private final ToolDescriptorInventoryLoader loader = new ToolDescriptorInventoryLoader();

    @Test
    void newFactoryAndCommonToolsAreExplicitReviewRequiredDescriptors() {
        ToolDescriptorCatalog catalog = ToolDescriptorCatalog.loadDefault();
        assertThat(catalog.inventory().descriptors())
                .filteredOn(entry -> Set.of(
                        "free_gift_inbound", "inventory_gain_inbound", "product_sales_ranking",
                        "sales_delivery_batch_allocate", "tax_group_invoice", "trace_code_format",
                        "shipment_pending_today", "pagination_previous").contains(entry.toolName()))
                .hasSize(8)
                .allSatisfy(entry -> {
                    assertThat(entry.provenance()).isEqualTo(DescriptorProvenance.EXPLICIT);
                    assertThat(entry.governanceStatus()).isEqualTo(ToolGovernanceStatus.REVIEW_REQUIRED);
                });
    }

    @Test
    void retiredRestaurantRuntimeToolsAreNotInTheCurrentCatalog() {
        ToolDescriptorCatalog catalog = ToolDescriptorCatalog.loadDefault();
        assertThat(catalog.inventory().descriptors())
                .extracting(ToolDescriptorInventoryEntry::toolName)
                .noneMatch(name -> name.startsWith("restaurant_"));
    }

    @Test
    void workProcessStandardFieldsHaveANewDescriptorVersion() {
        assertThat(ToolDescriptorCatalog.loadDefault().inventory().descriptors())
                .filteredOn(entry -> "canvas_work_process_catalog".equals(entry.toolName()))
                .singleElement().satisfies(entry -> assertThat(entry.version()).isEqualTo("1.1.0"));
    }

    @Test
    void newPurchaseGrantIsExplicitAuditMetadataAndHasNoRuntimePolicy() {
        var inventory = loader.loadDefault();
        var entries = inventory.descriptors().stream()
                .filter(entry -> PurchaseGrantExecuteTool.NAME.equals(entry.toolName())).toList();
        assertThat(entries).singleElement().satisfies(entry -> {
            assertThat(entry.implementationClass()).isEqualTo(PurchaseGrantExecuteTool.class.getName());
            assertThat(entry.provenance()).isEqualTo(DescriptorProvenance.EXPLICIT);
            assertThat(entry.actionType()).isEqualTo(ToolExecutor.ActionType.WRITE);
            assertThat(entry.riskLevel()).isEqualTo(ToolExecutor.RiskLevel.HIGH);
            assertThat(entry.requiresPermission()).isTrue();
            assertThat(entry.requiredPermissions()).containsExactly("procurement:read_write");
            assertThat(entry.allowedRoles()).isEmpty();
            assertThat(entry.domainTags()).containsExactly("purchase");
            assertThat(entry.governanceStatus()).isEqualTo(ToolGovernanceStatus.REVIEW_REQUIRED);
        });
        // D1 source audit is not a Gateway, scheduler or trigger authorization.
        assertThat(new RuntimeToolPolicyLoader().loadDefault().policies())
                .extracting(RuntimeToolPolicyEntry::toolName).doesNotContain(PurchaseGrantExecuteTool.NAME);
        assertThat(RuntimeToolDescriptorRegistry.loadDefault().findApproved(PurchaseGrantExecuteTool.NAME)).isEmpty();
        assertThat(RuntimeToolDescriptorRegistry.loadDefault().approvedToolNames()).hasSize(18);
    }

    @Test
    void loadsCurrentInventoryWithExactAuditStatisticsAndReviewDebt() {
        ToolDescriptorCatalog catalog = new ToolDescriptorCatalog(loader.loadDefault());
        ToolDescriptorStatistics statistics = catalog.statistics();

        assertThat(catalog.inventory().schemaVersion()).isEqualTo(1);
        // 2026-12-14 B728: hr_leave_withdraw adds one explicit WRITE/MEDIUM tool with preview.
        assertThat(catalog.inventory().expectedToolCount()).isEqualTo(515);
        assertThat(catalog.inventory().expectedLegacyCount()).isEqualTo(462);
        // Existing factory analysis adds one explicit, approved ANALYZE/LOW tool.
        assertThat(statistics.total()).isEqualTo(515);
        // 2026-10-29 S6-04: alert_rule_toggle declares UPDATE/MEDIUM/v2/roles and gets the first SCHEDULER write policy.
        assertThat(statistics.legacy()).isEqualTo(462);
        // 2026-09-15: #815 新增 source_individual_query，EXPLICIT/READ/LOW/REVIEW_REQUIRED；
        // 总数 584 → 585，LEGACY_INFERRED 不变。
        // 2026-08-27: 579 → 584 (+5, legacy 计数不变 — 全部落在 EXPLICIT 一侧)。
        // 这是一个**复合**delta, 至少叠加了两类已分别 merge 的改动:
        //   (a) 新增 EXPLICIT/REVIEW_REQUIRED 工具, 已逐个查过源码 getAccessMode() 与清册一致
        //       (READ/LOW/无需权限): unsupported_capability(#141/#185)、order_today、
        //       system_ai_value_summary、system_finding_action_plan、workdesk_role_capabilities
        //   (b) #185: 解析器盲区(方法签名限定返回类型读不到)曾把 3 个 WRITE/HIGH/需权限的工具
        //       误读成 READ/LOW/免权限, 修复后这 3 个工具的分类和风险等级同时改变
        //   restaurant_peak_hours_gold 的 getAccessMode() 缺失已由 #186 修复(改的是
        //   GoldBackedRestaurantTool.java 基类声明, 不改 YAML), 与本次计数变化无关。
        // ⚠️ 不逐工具手工拆分 (a)/(b) 对每个桶的贡献 —— 下面这组数字取自
        //   ToolDescriptorInventoryDriftTest(逐字段比对源码 586 个工具与清册, 该闸独立通过)
        //   跑出的真实统计, 不是手推算出来的, 避免编造一个自洽但不准的归因。
        // 2026-10-05: READ 445 → 443 / UPDATE 26 → 28 (各 ±2, 其余桶不动): work_process_task_start /
        // work_process_task_complete 由「按工具名后缀推断成 READ」改为显式声明 UPDATE (它们改任务状态,
        // 确认卡的影响说明要用「将修改……现有数据」措辞)。同 ToolDescriptorInventoryDriftTest 的
        // override actionType 61 → 63。riskLevel 桶不变 (UPDATE 的默认风险仍是 LOW)。
        // 2026-12-01 SEC-APPROVAL-NODE-1201 R2: approval_action_execute READ/LOW → UPDATE/HIGH + 只读预览
        // (READ -1 / UPDATE +1 / LOW -1 / HIGH +1 / previewSupported +1), 同 ToolDescriptorInventoryDriftTest。
        assertThat(statistics.actionTypes()).containsExactlyInAnyOrderEntriesOf(Map.of(
                ToolExecutor.ActionType.READ, 374L,
                ToolExecutor.ActionType.WRITE, 64L,
                ToolExecutor.ActionType.UPDATE, 35L,
                ToolExecutor.ActionType.DELETE, 11L,
                ToolExecutor.ActionType.ANALYZE, 11L,
                ToolExecutor.ActionType.GENERATE, 15L,
                ToolExecutor.ActionType.NOTIFY, 5L));
        assertThat(statistics.riskLevels()).containsExactlyInAnyOrderEntriesOf(Map.of(
                ToolExecutor.RiskLevel.LOW, 433L,
                ToolExecutor.RiskLevel.MEDIUM, 73L,
                ToolExecutor.RiskLevel.HIGH, 9L,
                ToolExecutor.RiskLevel.CRITICAL, 0L));
        // previewSupported 36 → 37 (+1): RestaurantDishDeleteTool 新增 doPreview() 实现 —— 安全改进
        // (高风险软删除工具现在支持"确认前先看变更预览"), 不是退化。见 ApprovedToolSourceMetadataTest
        // / RuntimeToolPolicyLoaderTest 同步更新。requiresPermission 41 → 44 (+3): 同上 (b) 的重新分类。
        // 2026-10-04: 37 → 39 (+2): work_process_task_start / work_process_task_complete 新增只读
        // doPreview() (报工在 AI 对话里走「预览 → 确认」), 同 ToolDescriptorInventoryDriftTest 42 → 44。
        // 2026-10-06: 39 → 47 (+8): 一线默认开放的 8 个日常写工具补只读 doPreview() (打卡 2 / 原料入库 + 领用 /
        // 周转框发出 + 归还 / 质检任务 + 不良登记), 同 ToolDescriptorInventoryDriftTest 的 override supportsPreview 44 → 52。
        // Controlled purchase now requires a real preview and current procurement permission.
        // user_disable v3 adds a zero-write preview; its FACTORY chat intent stays retired.
        // 2026-11-27 RECON-TOL-1127: 59 → 60 (+1): factory_config_agent 改对账容差走「预览 → 确认」, 同 ToolDescriptorInventoryDriftTest。
        // B798: seven material write previews.
        assertThat(statistics.previewSupported()).isEqualTo(71);
        // 2026-10-06: 44 → 45 (+1): report_sku_gross_margin 现在声明 procurement:price:view
        // (它返回售价/收入/成本/毛利, 门与 App 里同一份数据的入口同口径; 见下方登记)。
        // Supplier comparison v2 declares the existing procurement/finance read permission policy.
        // 2026-10-29 S6 gated-data rule: 13 role-gated tools now require a permission check; S5-12 adds purchase_statistics;
        // re-review: lineage_query opens again (traceability parity) and the 2 HACCP tools move to codes (-3).
        // 2026-11-03 strict sweep (follow-up of #1316): role gates where the data is only served by role-gated endpoints;
        // after the organizer's rulings (quality / cold chain / procurement / not-stricter) most became permission codes.
        assertThat(statistics.requiresPermission()).isEqualTo(90);
        // governanceStatus: REVIEW_REQUIRED 553 → 558 (+5), #815 再增 1 → 559;
        //   Factory analysis adds one APPROVED tool; REVIEW_REQUIRED_P0 remains unchanged.
        assertThat(statistics.governanceStatuses()).containsExactlyInAnyOrderEntriesOf(Map.of(
                ToolGovernanceStatus.REVIEW_REQUIRED, 484L,
                ToolGovernanceStatus.REVIEW_REQUIRED_P0, 12L,
                ToolGovernanceStatus.APPROVED, 18L,
                ToolGovernanceStatus.WAIVED, 0L));

        // 2026-08-27 (#185 修复解析器盲区后浮现): 这 3 个 LEGACY_INFERRED 的 HIGH 风险 WRITE
        // 财务工具, 源码里其实一直声明着 getRequiredPermissions() —— 此前被"限定返回类型读不到"
        // 的解析器盲区误读成"没有权限"。#185 已按判据"闸报出记录比源码更严时先怀疑尺子"修好了
        // 解析器, 不能靠删空这条断言把刚恢复的正确数据又含糊过去。⇒ 显式登记这 3 个已知例外
        // (而不是把 requiredPermissions().isEmpty() 整条撤掉), 这样以后再有 LEGACY_INFERRED
        // 工具悄悄长出未登记的权限仍然会被这道闸抓到。
        Set<String> legacyToolsWithKnownRequiredPermissions = Set.of(
                "sales_create_invoice", "finance_invoice_request", "finance_invoice_request_from_order");
        // 2026-10-06: 价格权限门 —— 显式登记而不是放宽上面的判据 (其它 LEGACY 工具仍必须是空集)
        // 2026-11-03: report_sku_gross_margin 改按 web SKU 毛利视图的财务读门 (登记在 gated-data-declared.tsv), 不再是价格权限例外
        Set<String> legacyToolsWithPriceViewPermission = Set.of();
        // 2026-10-29 S6 gated-data rule: tools that declare the codes of the direct API serving their data,
        // listed (with the exact codes) in ai/tool/gated-data-declared.tsv, which GatedDataToolAiPathPermissionTest
        // checks against the real declarations.
        Map<String, Set<String>> s6Declared = s6DeclaredCodes();
        // 2026-11-13: order_approval 源码 getRequiredPermissions() 声明 approval_quality_disposition:approve
        // (#1580 纪律排查加的审批权限门; #1625 已把清册 yaml 补齐, ToolDescriptorInventoryDriftTest 逐字段一致)。
        // 夜间全量自 11-10 起因这里仍要求 LEGACY 工具权限为空而红。显式登记精确权限码, 不放宽「其它 LEGACY 必须为空」。
        // 2026-12-01: sku_assemble 源码 getRequiredPermissions() 声明 production:read_write + rd:read_write
        // (0c0121765c 对齐 App 端 SKU 组装接口的权限门, 清册 yaml 已补, DriftTest 逐字段一致)。同样按精确码登记。
        Map<String, Set<String>> legacyDeclaredAfterDisciplineAudit = Map.of(
                "order_approval", Set.of("approval_quality_disposition:approve"),
                "sku_assemble", Set.of("production:read_write", "rd:read_write"),
                "customer_search", Set.of("sales:read", "sales:read_write", "finance:read", "finance:read_write"),
                "shipment_query", com.cretas.aims.security.ShipmentRecordReadAccess.PERMISSIONS,
                "shipment_by_customer", com.cretas.aims.security.ShipmentRecordReadAccess.PERMISSIONS,
                "shipment_by_date", com.cretas.aims.security.ShipmentRecordReadAccess.PERMISSIONS,
                "shipment_stats_query", com.cretas.aims.security.ShipmentRecordReadAccess.PERMISSIONS,
                "query_transport_line", com.cretas.aims.security.ShipmentRecordReadAccess.PERMISSIONS);
        // SEC-QUALITY-READS-REST-1206: quality-data tools declare the same quality read pair as the App's quality reads.
        Set<String> qualityReadGated = Set.of("approval_record_query", "quality_check_query",
                "quality_disposition_evaluate", "quality_record_query", "quality_stats_query", "quality_check_summary");
        // The two quality write tools require quality:read_write only.
        Set<String> qualityWriteGated = Set.of("quality_check_execute", "release_decision");
        assertThat(catalog.inventory().descriptors())
                .filteredOn(entry -> entry.provenance() == DescriptorProvenance.LEGACY_INFERRED)
                .allSatisfy(entry -> {
                    boolean controlledPurchase = "purchase_order_create".equals(entry.toolName());
                    boolean supplierComparison = "supplier_price_comparison".equals(entry.toolName());
                    boolean workflowAllocationPreview = "canvas_product_process_workflow_config".equals(entry.toolName());
                    // A new preview schema is explicitly v1.1; governance remains review-required.
                    boolean scopedLeaveSubmit = "hr_leave_submit".equals(entry.toolName());
                    String expectedVersion = controlledPurchase || supplierComparison || scopedLeaveSubmit ? "2.0.0"
                            : workflowAllocationPreview ? "1.1.0" : "1.0.0";
                    assertThat(entry.version()).isEqualTo(expectedVersion);
                    if (controlledPurchase) {
                        assertThat(entry.requiredPermissions()).containsExactly("procurement:read_write");
                        assertThat(entry.supportsPreview()).isTrue();
                        assertThat(entry.requiresPermission()).isTrue();
                    } else if (supplierComparison) {
                        assertThat(entry.requiredPermissions()).containsExactlyInAnyOrder("procurement:read_write", "finance:read_write");
                        assertThat(entry.requiresPermission()).isTrue();
                    } else if (legacyToolsWithKnownRequiredPermissions.contains(entry.toolName())) {
                        assertThat(entry.requiredPermissions()).containsExactly("finance:read_write");
                    } else if (legacyToolsWithPriceViewPermission.contains(entry.toolName())) {
                        assertThat(entry.requiredPermissions()).containsExactly("procurement:price:view");
                    } else if (legacyDeclaredAfterDisciplineAudit.containsKey(entry.toolName())) {
                        assertThat(entry.requiredPermissions()).containsExactlyInAnyOrderElementsOf(
                                legacyDeclaredAfterDisciplineAudit.get(entry.toolName()));
                    } else if (qualityReadGated.contains(entry.toolName())) {
                        assertThat(entry.requiredPermissions()).containsExactlyInAnyOrder("quality:read", "quality:read_write");
                    } else if (qualityWriteGated.contains(entry.toolName())) {
                        assertThat(entry.requiredPermissions()).containsExactly("quality:read_write");
                    } else if (s6Declared.containsKey(entry.toolName())) {
                        assertThat(entry.requiredPermissions()).containsExactlyInAnyOrderElementsOf(
                                s6Declared.get(entry.toolName()));
                    } else {
                        assertThat(entry.requiredPermissions()).isEmpty();
                    }
                    assertThat(entry.governanceStatus()).isIn(
                            ToolGovernanceStatus.REVIEW_REQUIRED,
                            ToolGovernanceStatus.REVIEW_REQUIRED_P0);
                });
        assertThat(catalog.inventory().descriptors())
                .filteredOn(entry -> entry.governanceStatus() == ToolGovernanceStatus.APPROVED)
                .extracting(ToolDescriptorInventoryEntry::toolName)
                .containsExactlyInAnyOrder(
                        "user_disable",
                        "canvas_product_work_process_draft_preview",
                        "canvas_work_process_catalog",
                        "canvas_toggle_module",
                        "canvas_toggle_tool",
                        "canvas_toggle_skill",
                        "canvas_update_field",
                        "canvas_update_trigger_chain",
                        "canvas_apply_template",
                        "product_create",
                        "material_stock_summary",
                        "material_batch_query",
                        "material_expired_query",
                        "smartbi_factory_analysis",
                        "alert_rule_toggle",
                        "factory_shortage_config_update", "factory_trade_caliber_config_update", "factory_language_config_update");
    }

    @Test
    void exposesUniqueLookupsAndKeepsTheRemainingP0SetReviewBlocked() {
        ToolDescriptorCatalog catalog = ToolDescriptorCatalog.loadDefault();
        Set<String> actualP0 = catalog.inventory().descriptors().stream()
                .filter(entry -> entry.governanceStatus() == ToolGovernanceStatus.REVIEW_REQUIRED_P0)
                .map(ToolDescriptorInventoryEntry::toolName)
                .collect(Collectors.toUnmodifiableSet());
        Set<String> approvedP0 = Set.of("user_disable");

        assertThat(actualP0).containsExactlyInAnyOrderElementsOf(
                ToolDescriptorInventoryLoader.P0_TOOL_NAMES.stream()
                        .filter(toolName -> !toolName.startsWith("restaurant_")
                                && !approvedP0.contains(toolName))
                        .collect(Collectors.toUnmodifiableSet()));
        // Retired restaurant P0 names remain in the shared historical allowlist,
        // but no longer have descriptors. Only current descriptors count here.
        assertThat(actualP0).hasSize(12);
        for (String toolName : actualP0) {
            ToolDescriptorInventoryEntry byName = catalog.findByToolName(toolName).orElseThrow();
            assertThat(byName.governanceStatus()).isEqualTo(ToolGovernanceStatus.REVIEW_REQUIRED_P0);
            assertThat(catalog.findByImplementationClass(byName.implementationClass()))
                    .containsSame(byName);
        }
        for (String toolName : approvedP0) {
            assertThat(catalog.findByToolName(toolName).orElseThrow().governanceStatus())
                    .isEqualTo(ToolGovernanceStatus.APPROVED);
        }
        assertThat(catalog.findByToolName("does_not_exist")).isEmpty();
        assertThat(catalog.findByImplementationClass("com.example.DoesNotExist")).isEmpty();
    }

    @Test
    void rejectsDuplicateKeysAliasesAndOversizedDocuments() {
        String valid = oneExplicitDescriptorYaml();

        assertThatThrownBy(() -> loader.load(new StringReader(
                valid.replace("schemaVersion: 1", "schemaVersion: 1\nschemaVersion: 1"))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("invalid tool descriptor inventory YAML")
                .hasCauseInstanceOf(YAMLException.class);

        String aliased = valid
                .replace("expectedToolCount: 1", "expectedToolCount: 2")
                .replace("  - toolName:", "  - &entry\n    toolName:")
                + "  - *entry\n";
        assertThatThrownBy(() -> loader.load(new StringReader(aliased)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("invalid tool descriptor inventory YAML")
                .hasCauseInstanceOf(YAMLException.class);

        String oversized = valid.replace(
                "domainTags: [test]",
                "domainTags: ['" + "a".repeat(ToolDescriptorInventoryLoader.YAML_CODE_POINT_LIMIT)
                        + "']");
        assertThatThrownBy(() -> loader.load(new StringReader(oversized)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("invalid tool descriptor inventory YAML")
                .hasCauseInstanceOf(YAMLException.class);
    }

    @Test
    void rejectsUnknownFieldsIllegalEnumsBlankIdentityAndMissingResources() {
        String valid = oneExplicitDescriptorYaml();

        assertThatThrownBy(() -> loader.load(new StringReader(
                valid.replace("schemaVersion: 1", "schemaVersion: 1\nunknownRoot: true"))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("unknown=[unknownRoot]");
        assertThatThrownBy(() -> loader.load(new StringReader(
                valid.replace("actionType: READ", "actionType: EXECUTE"))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("illegal value EXECUTE");
        assertThatThrownBy(() -> loader.load(new StringReader(
                valid.replace("implementationClass: com.example.SafeTool",
                        "implementationClass: ''"))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("implementationClass must be a non-blank string");
        assertThatThrownBy(() -> loader.load(new StringReader(
                valid.replace("    allowedRoles: []\n", ""))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("explicit descriptor is missing allowedRoles");
        assertThatThrownBy(() -> loader.loadResource("ai/tool/gateway/missing.yaml"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("resource not found");
    }

    @Test
    void rejectsWaiverOrIncompleteApprovalForP0Tools() {
        String incompleteApproval = oneExplicitDescriptorYaml()
                .replace("safe_test", "canvas_set_user_permission")
                .replace("requiredPermissions: [test:execute]", "requiredPermissions: []");
        assertThatThrownBy(() -> loader.load(new StringReader(incompleteApproval)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("complete explicit source authorization metadata");

        String waiver = incompleteApproval.replace(
                "governanceStatus: APPROVED", "governanceStatus: WAIVED");
        assertThatThrownBy(() -> loader.load(new StringReader(waiver)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("P0 tool must be REVIEW_REQUIRED_P0 or fully explicit APPROVED");
    }

    @Test
    void rejectsUnpairedOrInvalidDiscoveryFieldsWithToolName() {
        String base = oneExplicitDescriptorYaml();
        String desc = base.replace("toolName: safe_test", "toolName: safe_test\n    description: test");
        String examples = base.replace("toolName: safe_test", "toolName: safe_test\n    examples: [example]");
        assertThatThrownBy(() -> loader.load(new StringReader(desc)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("safe_test").hasMessageContaining("together");
        assertThatThrownBy(() -> loader.load(new StringReader(examples)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("safe_test").hasMessageContaining("together");
        assertThatThrownBy(() -> loader.load(new StringReader(desc.replace("description: test", "description: test\n    examples: []"))))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("safe_test").hasMessageContaining("examples");
    }

    private String oneExplicitDescriptorYaml() {
        return """
                schemaVersion: 1
                expectedToolCount: 1
                expectedLegacyCount: 0
                descriptors:
                  - toolName: safe_test
                    implementationClass: com.example.SafeTool
                    provenance: EXPLICIT
                    actionType: READ
                    riskLevel: LOW
                    supportsPreview: false
                    requiresPermission: true
                    requiredPermissions: [test:execute]
                    allowedRoles: []
                    version: 1.0.0
                    domainTags: [test]
                    overrideFlags:
                      actionType: true
                      riskLevel: true
                      supportsPreview: true
                      requiresPermission: true
                      hasPermission: true
                      requiredPermissions: true
                      version: true
                      domainTags: true
                    governanceStatus: APPROVED
                """;
    }

    /** tool → codes, for the CODES lines of ai/tool/gated-data-declared.tsv (ROLES lines declare no codes). */
    static Map<String, Set<String>> s6DeclaredCodes() {
        Map<String, Set<String>> result = new java.util.HashMap<>();
        try (java.io.BufferedReader in = new java.io.BufferedReader(new java.io.InputStreamReader(
                ToolDescriptorCatalogTest.class.getResourceAsStream("/ai/tool/gated-data-declared.tsv"),
                java.nio.charset.StandardCharsets.UTF_8))) {
            for (String line; (line = in.readLine()) != null; ) {
                if (line.isBlank() || line.startsWith("#")) continue;
                String[] cols = line.split("	");
                if ("CODES".equals(cols[1])) result.put(cols[0], Set.of(cols[2].split(",")));
            }
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
        return result;
    }
}
