package com.cretas.aims.controller;

import com.cretas.aims.annotation.RequireModule;
import com.cretas.aims.annotation.RequirePermission;
import com.cretas.aims.dto.common.ApiResponse;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.PriceMaskResolver;
import com.cretas.aims.service.yield.costview.CostLaborRateRuleService;
import com.cretas.aims.service.yield.costview.CostLaborRateRuleService.*;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

@RestController
@RequestMapping("/api/mobile/{factoryId}/production/cost-labor-review/rules")
@RequireModule("production_report")
@RequiredArgsConstructor
public class CostLaborRateRuleController {
    private final CostLaborRateRuleService service;
    private final PriceMaskResolver prices;

    @GetMapping
    @RequirePermission({"production:read"})
    public ResponseEntity<ApiResponse<RuleList>> list(@PathVariable String factoryId, HttpServletRequest request) {
        actor(factoryId, request);
        return response(service.list(factoryId, masked(request)));
    }

    @PostMapping
    @RequirePermission({"production:read_write", "finance:read_write"})
    public ResponseEntity<ApiResponse<Version>> create(@PathVariable String factoryId,
            @RequestBody Edit body, HttpServletRequest request) {
        long actorId = actor(factoryId, request);
        boolean mask = masked(request);
        return response(Version.of(service.create(factoryId, actorId, body), mask));
    }

    @PutMapping("/{ruleId}")
    @RequirePermission({"production:read_write", "finance:read_write"})
    public ResponseEntity<ApiResponse<Version>> edit(@PathVariable String factoryId, @PathVariable UUID ruleId,
            @RequestBody Edit body, HttpServletRequest request) {
        long actorId = actor(factoryId, request);
        boolean mask = masked(request);
        return response(Version.of(service.edit(factoryId, ruleId, actorId, body), mask));
    }

    @PostMapping("/{ruleId}/revoke")
    @RequirePermission({"production:read_write", "finance:read_write"})
    public ResponseEntity<ApiResponse<Version>> revoke(@PathVariable String factoryId, @PathVariable UUID ruleId,
            @RequestBody Revoke body, HttpServletRequest request) {
        long actorId = actor(factoryId, request);
        boolean mask = masked(request);
        return response(Version.of(service.revoke(factoryId, ruleId, actorId, body), mask));
    }

    @PostMapping("/copy-from-payroll")
    @RequirePermission({"production:read_write", "finance:read_write"})
    public ResponseEntity<ApiResponse<CopyReceipt>> copy(@PathVariable String factoryId, HttpServletRequest request) {
        return response(service.copyFromPayroll(factoryId, actor(factoryId, request)));
    }

    private static long actor(String factoryId, HttpServletRequest request) {
        return AuthenticatedActor.current(request)
                .filter(actor -> !actor.isPlatformAdmin() && factoryId.equals(actor.factoryId()))
                .orElseThrow(() -> CostLaborRateRuleService.error(403, "tenant")).id();
    }

    private boolean masked(HttpServletRequest request) {
        return prices.shouldMaskPrice(request.getHeader(HttpHeaders.AUTHORIZATION));
    }

    private static <T> ResponseEntity<ApiResponse<T>> response(T body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.success(body));
    }
}
