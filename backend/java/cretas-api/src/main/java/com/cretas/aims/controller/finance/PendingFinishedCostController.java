package com.cretas.aims.controller.finance;

import com.cretas.aims.annotation.RequirePermission;
import com.cretas.aims.dto.common.ApiResponse;
import com.cretas.aims.service.finance.PendingFinishedCostService;
import com.cretas.aims.service.finance.PendingSemiCostService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/mobile/{factoryId}/finance/pending-finished-costs")
@RequirePermission("finance:read_write")
public class PendingFinishedCostController {
    private final PendingFinishedCostService costs;

    @GetMapping("/policy")
    public ApiResponse<com.cretas.aims.service.finance.CostPeriodPolicy> policy(@PathVariable String factoryId) {
        return ApiResponse.success(costs.policy(factoryId));
    }

    @PostMapping("/policy")
    @com.cretas.aims.config.RequireRole({"factory_super_admin"})
    public ApiResponse<com.cretas.aims.service.finance.CostPeriodPolicy> configure(@PathVariable String factoryId,
            @RequestBody com.cretas.aims.service.finance.CostPeriodPolicy policy) {
        return ApiResponse.success(costs.configure(factoryId,policy));
    }

    @GetMapping
    public ApiResponse<List<PendingFinishedCostService.Pool>> list(@PathVariable String factoryId) {
        return ApiResponse.success(costs.list(factoryId));
    }

    @GetMapping("/waiting-on-source")
    public ApiResponse<List<PendingFinishedCostService.Waiting>> waiting(@PathVariable String factoryId) {
        return ApiResponse.success(costs.waiting(factoryId));
    }

    @PostMapping("/{batchId}/inherit")
    public ApiResponse<PendingSemiCostService.Result> inherit(@PathVariable String factoryId,
            @PathVariable String batchId) {
        return ApiResponse.success(costs.inherit(factoryId,batchId));
    }

    @PostMapping("/{batchId}")
    public ApiResponse<PendingSemiCostService.Result> enter(@PathVariable String factoryId,
            @PathVariable String batchId, @RequestBody PendingSemiCostService.Entry input) {
        return ApiResponse.success(costs.enter(factoryId,batchId,input));
    }
}
