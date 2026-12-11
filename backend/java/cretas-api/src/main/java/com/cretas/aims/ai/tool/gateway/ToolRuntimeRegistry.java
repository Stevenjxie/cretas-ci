package com.cretas.aims.ai.tool.gateway;

import com.cretas.aims.ai.tool.ToolExecutor;
import com.cretas.aims.ai.tool.ToolRegistry;
import com.cretas.aims.ai.tool.gateway.descriptor.RuntimeToolDescriptorRegistry;
import com.cretas.aims.entity.config.FactoryToolConfig;
import com.cretas.aims.entity.enums.FactoryUserRole;
import com.cretas.aims.repository.config.FactoryToolConfigRepository;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.Optional;
import java.util.Set;

/** Joins approved runtime policy to the exact registered Spring Tool implementation. */
@Component
public class ToolRuntimeRegistry {

    private final ToolRegistry toolRegistry;
    private final FactoryToolConfigRepository factoryToolConfigRepository;
    private final RuntimeToolDescriptorRegistry descriptorRegistry;
    private final ToolDescriptorPolicyResolver policyResolver;

    @Autowired
    public ToolRuntimeRegistry(
            ToolRegistry toolRegistry,
            FactoryToolConfigRepository factoryToolConfigRepository) {
        this(toolRegistry, factoryToolConfigRepository, RuntimeToolDescriptorRegistry.loadDefault());
    }

    ToolRuntimeRegistry(
            ToolRegistry toolRegistry,
            FactoryToolConfigRepository factoryToolConfigRepository,
            RuntimeToolDescriptorRegistry descriptorRegistry) {
        this.toolRegistry = toolRegistry;
        this.factoryToolConfigRepository = factoryToolConfigRepository;
        this.descriptorRegistry = descriptorRegistry;
        this.policyResolver = new ToolDescriptorPolicyResolver(descriptorRegistry);
    }

    /**
     * Whether an approved runtime policy exists for this tool. Callers that may run a tool either
     * through this gateway or on a legacy path use it to pick the gateway whenever one exists; the
     * gateway still decides the call (source, principal, permissions, confirmation).
     */
    public boolean isGoverned(String toolName) {
        // An unavailable policy is not evidence that a tool is ungoverned. Propagate the
        // classification failure so callers cannot fall back to a legacy write path.
        return toolName != null && descriptorRegistry.findApproved(toolName).isPresent();
    }

    /**
     * Declared action type of an approved tool, independent of who asks (B397 platform write
     * refusal needs it before admission). Empty for tools without an approved policy.
     */
    public Optional<ToolExecutor.ActionType> approvedActionType(String toolName) {
        return toolName == null
                ? Optional.empty()
                : descriptorRegistry.findApproved(toolName).map(ToolDescriptor::actionType);
    }

    public Optional<ResolvedTool> resolve(
            ToolExecutionCommand command,
            ExecutionPrincipal trustedCurrentPrincipal) {
        try {
            Optional<ToolDescriptor> descriptorOptional =
                    policyResolver.resolve(command, trustedCurrentPrincipal);
            if (descriptorOptional.isEmpty()) {
                return Optional.empty();
            }
            ToolDescriptor descriptor = descriptorOptional.get();
            Optional<String> implementationOptional =
                    descriptorRegistry.approvedImplementationClass(command.toolName());
            if (implementationOptional.isEmpty()) {
                return Optional.empty();
            }
            Optional<ToolExecutor> executorOptional = toolRegistry.getExecutor(command.toolName());
            boolean dedicatedShortage = command.source() == ToolExecutionSource.INTERNAL_SERVICE
                    && com.cretas.aims.service.config.aiconfig.FactoryShortageConfigService.NAME.equals(command.toolName());
            if (executorOptional.isEmpty() && (command.source() == ToolExecutionSource.HTTP_CONTROLLER || dedicatedShortage)) {
                executorOptional = toolRegistry.getGatewayOnlyExecutor(command.toolName());
            }
            if (executorOptional.isEmpty()) {
                return Optional.empty();
            }
            ToolExecutor executor = executorOptional.get();
            String targetClassName = AopUtils.getTargetClass(executor).getName();
            if (!implementationOptional.get().equals(targetClassName)
                    || !executor.isEnabled()
                    || !descriptor.toolName().equals(executor.getToolName())
                    || !descriptor.version().equals(executor.getVersion())
                    || descriptor.actionType() != executor.getActionType()
                    || descriptor.riskLevel() != executor.getRiskLevel()
                    || descriptor.supportsPreview() != executor.supportsPreview()
                    || !descriptor.requiredPermissions().equals(executor.getRequiredPermissions())
                    || !descriptor.domainTags().equals(executor.getDomainTags())
                    || !executor.requiresPermission()
                    || !hasExactRoleBehavior(descriptor, executor)
                    || !requiredRolesCovered(descriptor, executor)
                    || !hasExactEgressBehavior(descriptor, executor)) {
                return Optional.empty();
            }

            Optional<FactoryToolConfig> factoryOverride =
                    factoryToolConfigRepository.findByFactoryIdAndToolName(
                            trustedCurrentPrincipal.tenantId(), command.toolName());
            if (factoryOverride.isPresent()
                    && !Boolean.TRUE.equals(factoryOverride.get().getEnabled())) {
                return Optional.empty();
            }
            // No override row deliberately inherits the globally registered/enabled Tool state.
            return Optional.of(new ResolvedTool(
                    descriptor, executor, ResolutionLane.APPROVED_POLICY));
        } catch (RuntimeException unavailableRuntimeTruth) {
            return Optional.empty();
        }
    }

    public record ResolvedTool(
            ToolDescriptor descriptor,
            ToolExecutor executor,
            ResolutionLane lane) {

        /** Keeps existing explicit-policy tests and callers source compatible. */
        public ResolvedTool(ToolDescriptor descriptor, ToolExecutor executor) {
            this(descriptor, executor, ResolutionLane.APPROVED_POLICY);
        }
    }

    public enum ResolutionLane {
        APPROVED_POLICY,
        LEGACY_INTENT_DISPATCH_MIGRATION
    }

    /**
     * S6 (2026-11-03): {@link ToolExecutor#getRequiredRoles} is enforced by ToolRbacEnforcer on the legacy execution
     * sites, not by this lane. A tool that declares required roles may only resolve here when the descriptor's
     * allowed roles (which this lane enforces) already stay inside them; otherwise it fails closed (unavailable,
     * never ungated), so promoting a LEGACY tool cannot silently drop its role requirement.
     */
    static boolean requiredRolesCovered(ToolDescriptor descriptor, ToolExecutor executor) {
        Set<String> required = executor.getRequiredRoles();
        if (required == null || required.isEmpty()) {
            return true;
        }
        return !descriptor.allowedRoles().isEmpty() && required.containsAll(descriptor.allowedRoles());
    }

    private static boolean hasExactRoleBehavior(
            ToolDescriptor descriptor,
            ToolExecutor executor) {
        for (FactoryUserRole role : FactoryUserRole.values()) {
            if (executor.hasPermission(role.name())
                    != descriptor.allowedRoles().contains(role.name())) {
                return false;
            }
        }
        return !executor.hasPermission(null) && !executor.hasPermission("unknown_role");
    }

    static boolean hasExactEgressBehavior(
            ToolDescriptor descriptor,
            ToolExecutor executor) {
        return switch (descriptor.egressPolicy().mode()) {
            case DENY_ALL -> !(executor instanceof EgressCapableTool);
            case ALLOWLIST_ONLY -> hasExactAllowlist(descriptor, executor);
            case LEGACY_UNSPECIFIED -> false;
        };
    }

    private static boolean hasExactAllowlist(
            ToolDescriptor descriptor,
            ToolExecutor executor) {
        if (!(executor instanceof EgressCapableTool egressCapableTool)) {
            return false;
        }
        Set<String> declaredDestinations = egressCapableTool.getEgressDestinationIds();
        if (declaredDestinations == null || declaredDestinations.isEmpty()) {
            return false;
        }
        Set<String> immutableDestinations = ContractValidation.immutableNonBlankSet(
                declaredDestinations, "egressDestinationIds");
        return immutableDestinations.equals(
                descriptor.egressPolicy().allowedDestinations());
    }
}
