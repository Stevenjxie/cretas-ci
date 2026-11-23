package com.cretas.aims.ai.tool.gateway.descriptor;

import com.cretas.aims.ai.tool.gateway.DescriptorProvenance;
import com.cretas.aims.ai.tool.gateway.EgressMode;
import com.cretas.aims.ai.tool.gateway.ToolDescriptor;
import com.cretas.aims.ai.tool.gateway.ToolExecutionSource;
import com.cretas.aims.entity.enums.FactoryType;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RuntimeToolDescriptorRegistryTest {

    private final ToolDescriptorInventory inventory =
            new ToolDescriptorInventoryLoader().loadDefault();
    private final RuntimeToolPolicyManifest manifest =
            new RuntimeToolPolicyLoader().loadDefault();

    @Test
    void exposesOnlyExplicitApprovedP0Policies() {
        RuntimeToolDescriptorRegistry registry =
                new RuntimeToolDescriptorRegistry(inventory, manifest);

        assertThat(registry.approvedToolNames())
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
                        // 2026-08-14: bom_adjust 随 9 个老式 BOM 写入工具退役, 从 P0 集合摘除。
                        // 下面三条只读物料工具不受影响, 必须保留。
                        "material_stock_summary",
                        "material_batch_query",
                        "material_expired_query",
                        "smartbi_factory_analysis",
                        "alert_rule_toggle",
                        "factory_shortage_config_update", "factory_trade_caliber_config_update", "factory_language_config_update");
        for (String toolName : registry.approvedToolNames()) {
            ToolDescriptor descriptor = registry.findApproved(toolName).orElseThrow();
            assertThat(descriptor.provenance()).isEqualTo(DescriptorProvenance.EXPLICIT);
            assertThat(descriptor.requiredPermissions().isEmpty()
                    && descriptor.allowedRoles().isEmpty()).isFalse();
            assertThat(descriptor.allowedBusinessTypes()).isNotEmpty();
        }
        assertThat(registry.findApproved("canvas_work_process_catalog").orElseThrow().version())
                .isEqualTo("1.1.0");
        assertThat(registry.findApproved("smartbi_factory_analysis").orElseThrow())
                .satisfies(descriptor -> {
                    assertThat(descriptor.version()).isEqualTo("1.0.0");
                    assertThat(descriptor.actionType())
                            .isEqualTo(com.cretas.aims.ai.tool.ToolExecutor.ActionType.ANALYZE);
                    assertThat(descriptor.riskLevel())
                            .isEqualTo(com.cretas.aims.ai.tool.ToolExecutor.RiskLevel.LOW);
                    assertThat(descriptor.allowedBusinessTypes())
                            .containsExactly(FactoryType.FACTORY);
                    assertThat(descriptor.requiredPermissions()).containsExactly("analytics:read");
                    assertThat(descriptor.allowedSources())
                            .containsExactly(ToolExecutionSource.HTTP_CONTROLLER);
                    assertThat(descriptor.egressPolicy().mode())
                            .isEqualTo(EgressMode.ALLOWLIST_ONLY);
                    assertThat(descriptor.egressPolicy().allowedDestinations())
                            .containsExactly("python-smartbi.factory-chart-analysis.v1");
                });
        assertThat(registry.findApproved("canvas_product_work_process_draft_preview").orElseThrow())
                .satisfies(descriptor -> {
                    assertThat(descriptor.version()).isEqualTo("1.0.0");
                    assertThat(descriptor.supportsPreview()).isTrue();
                    assertThat(descriptor.allowedSources())
                            .containsExactly(ToolExecutionSource.HTTP_CONTROLLER);
                    assertThat(descriptor.allowedRoles())
                            .containsExactlyInAnyOrder("factory_super_admin", "permission_admin");
                });
        assertThat(ToolDescriptorInventoryLoader.P0_TOOL_NAMES)
                .filteredOn(toolName -> !toolName.startsWith("restaurant_")
                        && !registry.approvedToolNames().contains(toolName))
                // 18 → 17: bom_version_approve 随 9 个老式 BOM 写入工具退役。
                // 这里数的是「P0 里尚未进入 approved 集合的」, 少一个工具就该少一个。
                .hasSize(12)
                .allSatisfy(toolName -> assertThat(registry.findApproved(toolName)).isEmpty());
        assertThat(registry.findApproved("restaurant_sales_overview")).isEmpty();
        assertThat(registry.findApproved("does_not_exist")).isEmpty();
        assertThat(registry.findApproved(" ")).isEmpty();
    }

    @Test
    void rejectsMissingExtraAndDriftedRuntimePolicies() {
        RuntimeToolPolicyManifest missing = new RuntimeToolPolicyManifest(
                1, 1, List.of(manifest.policies().get(0)));
        assertThatThrownBy(() -> new RuntimeToolDescriptorRegistry(inventory, missing))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("must exactly match APPROVED inventory")
                .hasMessageContaining("material_batch_query");

        RuntimeToolPolicyEntry first = manifest.policies().get(0);
        RuntimeToolPolicyEntry extraEntry = copy(first,
                "com.example.UnapprovedTool", "unapproved_tool", first.version());
        List<RuntimeToolPolicyEntry> extraPolicies = new ArrayList<>(manifest.policies());
        extraPolicies.add(extraEntry);
        RuntimeToolPolicyManifest extra = new RuntimeToolPolicyManifest(1, extraPolicies.size(), extraPolicies);
        assertThatThrownBy(() -> new RuntimeToolDescriptorRegistry(inventory, extra))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("unapproved=[unapproved_tool]");

        RuntimeToolPolicyEntry driftedEntry = copy(
                first, first.implementationClass(), first.toolName(), "2.0.1");
        RuntimeToolPolicyManifest drifted = new RuntimeToolPolicyManifest(
                1, manifest.policies().size(), manifest.policies().stream()
                        .map(policy -> policy.toolName().equals(first.toolName())
                                ? driftedEntry : policy)
                        .toList());
        assertThatThrownBy(() -> new RuntimeToolDescriptorRegistry(inventory, drifted))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("runtime policy drift for user_disable: version");

        RuntimeToolPolicyEntry sourceDrift = copy(
                first, "com.example.UserDisableTool", first.toolName(), first.version());
        RuntimeToolPolicyManifest sourceDriftManifest = new RuntimeToolPolicyManifest(
                1, manifest.policies().size(), manifest.policies().stream()
                        .map(policy -> policy.toolName().equals(first.toolName())
                                ? sourceDrift : policy)
                        .toList());
        assertThatThrownBy(() -> new RuntimeToolDescriptorRegistry(
                inventory, sourceDriftManifest))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("runtime policy drift for user_disable: implementationClass");

        RuntimeToolPolicyEntry permissionDrift = copyWithPermissions(
                first, Set.of("hr:read"));
        RuntimeToolPolicyManifest permissionDriftManifest = new RuntimeToolPolicyManifest(
                1, manifest.policies().size(), manifest.policies().stream()
                        .map(policy -> policy.toolName().equals(first.toolName())
                                ? permissionDrift : policy)
                        .toList());
        assertThatThrownBy(() -> new RuntimeToolDescriptorRegistry(
                inventory, permissionDriftManifest))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("runtime policy drift for user_disable: requiredPermissions");
    }

    @Test
    void flippingAnotherP0ToApprovedWithoutRuntimePolicyStillFailsClosed() {
        ToolDescriptorInventoryEntry target = inventory.descriptors().stream()
                .filter(entry -> entry.toolName().equals("canvas_set_user_permission"))
                .findFirst()
                .orElseThrow();
        ToolDescriptorInventoryEntry forgedApproval = new ToolDescriptorInventoryEntry(
                target.toolName(),
                target.implementationClass(),
                DescriptorProvenance.EXPLICIT,
                target.actionType(),
                target.riskLevel(),
                target.supportsPreview(),
                true,
                Set.of("permission:explicit-review-required"),
                Set.of(),
                "2.0.0",
                Set.of("canvas", "identity"),
                new ToolDescriptorOverrideFlags(true, true, true, true, true, true, true, true),
                ToolGovernanceStatus.APPROVED);
        List<ToolDescriptorInventoryEntry> forgedEntries = inventory.descriptors().stream()
                .map(entry -> entry.toolName().equals(target.toolName()) ? forgedApproval : entry)
                .toList();
        ToolDescriptorInventory forgedInventory = new ToolDescriptorInventory(
                1, inventory.expectedToolCount(), inventory.expectedLegacyCount() - 1, forgedEntries);

        assertThatThrownBy(() -> new RuntimeToolDescriptorRegistry(forgedInventory, manifest))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("missing=[canvas_set_user_permission]");
    }

    private RuntimeToolPolicyEntry copy(
            RuntimeToolPolicyEntry source,
            String implementationClass,
            String toolName,
            String version) {
        return new RuntimeToolPolicyEntry(
                implementationClass,
                toolName,
                source.actionType(),
                source.riskLevel(),
                source.requiredPermissions(),
                source.allowedRoles(),
                source.allowedBusinessTypes(),
                source.domainTags(),
                version,
                source.supportsPreview(),
                source.confirmationPolicy(),
                source.approvalPolicy(),
                source.idempotencyPolicy(),
                source.dataClassification(),
                source.allowedSources(),
                source.egressPolicy(),
                source.provenance());
    }

    private RuntimeToolPolicyEntry copyWithPermissions(
            RuntimeToolPolicyEntry source,
            Set<String> requiredPermissions) {
        return new RuntimeToolPolicyEntry(
                source.implementationClass(),
                source.toolName(),
                source.actionType(),
                source.riskLevel(),
                requiredPermissions,
                source.allowedRoles(),
                source.allowedBusinessTypes(),
                source.domainTags(),
                source.version(),
                source.supportsPreview(),
                source.confirmationPolicy(),
                source.approvalPolicy(),
                source.idempotencyPolicy(),
                source.dataClassification(),
                source.allowedSources(),
                source.egressPolicy(),
                source.provenance());
    }
}
