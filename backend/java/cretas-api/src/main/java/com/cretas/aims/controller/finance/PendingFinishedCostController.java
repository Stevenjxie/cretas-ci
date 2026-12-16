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

    @GetMapping
    public ApiResponse<List<PendingFinishedCostService.Pool>> list(@PathVariable String factoryId) {
        return ApiResponse.success(costs.list(factoryId));
    }

    @PostMapping("/{batchId}")
    public ApiResponse<PendingSemiCostService.Result> enter(@PathVariable String factoryId,
            @PathVariable String batchId, @RequestBody PendingSemiCostService.Entry input) {
        return ApiResponse.success(costs.enter(factoryId,batchId,input));
    }
}
