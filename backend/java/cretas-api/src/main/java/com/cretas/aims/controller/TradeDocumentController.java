package com.cretas.aims.controller;

import com.cretas.aims.annotation.RequireModule;
import com.cretas.aims.annotation.RequirePermission;
import com.cretas.aims.dto.common.ApiResponse;
import com.cretas.aims.entity.CollaborationDocument;
import com.cretas.aims.entity.User;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.service.TradeErrorCode;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.security.ActorIdentityGuard;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.PriceMaskResolver;
import com.cretas.aims.service.BatchFeeService;
import com.cretas.aims.service.CollaborationService;
import com.cretas.aims.service.PermissionService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/mobile/{factoryId}/trade-documents")
public class TradeDocumentController {
    private final CollaborationService tasks;
    private final BatchFeeService fees;
    private final UserRepository users;
    private final PermissionService permissions;
    private final PriceMaskResolver prices;

    private User caller(String factory) {
        var actor = AuthenticatedActor.fromCurrentExecution().filter(a -> factory.equals(a.factoryId()))
                .orElseThrow(() -> new BusinessException(403, TradeErrorCode.FACTORY_ONLY.name()));
        return ActorIdentityGuard.resolveFactoryUser(users, actor.id(), actor)
                .filter(u -> u.getRoleEnum() != null)
                .orElseThrow(() -> new BusinessException(403, TradeErrorCode.FACTORY_ONLY.name()));
    }

    @GetMapping("/tasks")
    @RequireModule("operations")
    @RequirePermission({"dashboard:read", "operations:read"})
    public ApiResponse<List<CollaborationDocument>> list(@PathVariable String factoryId) {
        var user = caller(factoryId);
        return ApiResponse.success(tasks.list(factoryId, user.getRoleEnum(),
                permissions.hasPermission(user, "operations:read_write")));
    }

    @PostMapping("/tasks")
    @RequireModule("operations")
    @RequirePermission({"operations:read_write"})
    public ApiResponse<CollaborationDocument> create(@PathVariable String factoryId,
            @Valid @RequestBody CollaborationService.Create request) {
        caller(factoryId);
        return ApiResponse.success(tasks.create(factoryId, request));
    }

    @PostMapping("/tasks/{id}/status")
    @RequireModule("operations")
    @RequirePermission({"dashboard:read", "operations:read"})
    public ApiResponse<CollaborationDocument> change(@PathVariable String factoryId, @PathVariable String id,
            @Valid @RequestBody CollaborationService.Change request) {
        return ApiResponse.success(tasks.change(factoryId, id, caller(factoryId).getRoleEnum(), request));
    }

    @GetMapping("/fees")
    @RequireModule("finance")
    @RequirePermission({"finance:read", "finance:read_write"})
    public ApiResponse<List<String>> numbers(@PathVariable String factoryId) {
        caller(factoryId);
        return ApiResponse.success(fees.numbers(factoryId));
    }

    @PostMapping("/fees")
    @RequireModule("finance")
    @RequirePermission({"finance:read_write"})
    public ApiResponse<String> register(@PathVariable String factoryId,
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @Valid @RequestBody BatchFeeService.Registration request) {
        caller(factoryId);
        if (prices.shouldMaskPrice(authorization)) throw new BusinessException(403, TradeErrorCode.PRICE_REQUIRED.name());
        fees.register(factoryId, request);
        return ApiResponse.success(request.feeNumber().strip());
    }

    @GetMapping("/fees/detail")
    @RequireModule("finance")
    @RequirePermission({"finance:read", "finance:read_write"})
    public ApiResponse<BatchFeeService.Detail> detail(@PathVariable String factoryId, @RequestParam String number,
            @RequestHeader(value = "Authorization", required = false) String authorization) {
        caller(factoryId);
        return ApiResponse.success(fees.detail(factoryId, number, prices.shouldMaskPrice(authorization)));
    }
}
