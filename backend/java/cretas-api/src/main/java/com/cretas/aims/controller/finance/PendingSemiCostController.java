package com.cretas.aims.controller.finance;

import com.cretas.aims.annotation.RequirePermission;
import com.cretas.aims.dto.common.ApiResponse;
import com.cretas.aims.service.finance.PendingSemiCostService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/mobile/{factoryId}/finance/pending-semi-costs")
@RequirePermission("finance:read_write")
public class PendingSemiCostController {
    private final PendingSemiCostService costs;

    @GetMapping
    public ApiResponse<List<PendingSemiCostService.Pool>> list(@PathVariable String factoryId) {
        return ApiResponse.success(costs.list(factoryId));
    }

    @PostMapping("/{stockId}")
    public ApiResponse<PendingSemiCostService.Result> enter(@PathVariable String factoryId,
            @PathVariable long stockId, @Valid @RequestBody PendingSemiCostService.Entry input) {
        return ApiResponse.success(costs.enter(factoryId, stockId, input));
    }
}
