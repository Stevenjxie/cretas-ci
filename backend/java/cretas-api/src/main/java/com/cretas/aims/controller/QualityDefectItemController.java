package com.cretas.aims.controller;

import com.cretas.aims.annotation.RequireModule;
import com.cretas.aims.annotation.RequirePermission;
import com.cretas.aims.dto.common.ApiResponse;
import com.cretas.aims.entity.QualityDefectItem;
import com.cretas.aims.repository.ProductionReportDefectItemRepository.DistributionRow;
import com.cretas.aims.service.quality.QualityDefectItemService;
import com.cretas.aims.service.quality.QualityDefectItemService.Definition;
import com.cretas.aims.service.quality.QualityDefectItemService.ProcessOption;
import com.cretas.aims.service.quality.QualityDefectItemService.StatusChange;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/mobile/{factoryId}/quality-defect-items")
@RequiredArgsConstructor
public class QualityDefectItemController {
    private final QualityDefectItemService service;

    @GetMapping
    @RequireModule("quality_inspection")
    @RequirePermission({"quality:read", "quality:read_write"})
    public ApiResponse<List<QualityDefectItem>> list(@PathVariable String factoryId,
            @RequestParam(required = false) String workProcessId) {
        return ApiResponse.success(service.list(factoryId, workProcessId, false));
    }

    @GetMapping("/enabled")
    @RequirePermission({"production:read", "production:read_write", "quality:read", "quality:read_write"})
    public ApiResponse<List<EnabledItem>> enabled(@PathVariable String factoryId, @RequestParam String workProcessId) {
        return ApiResponse.success(service.list(factoryId, workProcessId, true).stream()
                .map(item -> new EnabledItem(item.getId(), item.getCode(), item.getName())).toList());
    }

    @GetMapping("/processes")
    @RequireModule("quality_inspection")
    @RequirePermission({"quality:read", "quality:read_write"})
    public ApiResponse<List<ProcessOption>> processes(@PathVariable String factoryId) {
        return ApiResponse.success(service.listProcesses(factoryId));
    }

    @PostMapping
    @RequireModule("quality_inspection")
    @RequirePermission("quality:read_write")
    public ApiResponse<QualityDefectItem> create(@PathVariable String factoryId,
            @RequestAttribute("userId") Long actor, @RequestBody Definition definition) {
        return ApiResponse.success(service.create(factoryId, actor, definition));
    }

    @PutMapping("/{id}")
    @RequireModule("quality_inspection")
    @RequirePermission("quality:read_write")
    public ApiResponse<QualityDefectItem> update(@PathVariable String factoryId, @PathVariable UUID id,
            @RequestBody Definition definition) {
        return ApiResponse.success(service.update(factoryId, id, definition));
    }

    @PutMapping("/{id}/status")
    @RequireModule("quality_inspection")
    @RequirePermission("quality:read_write")
    public ApiResponse<QualityDefectItem> status(@PathVariable String factoryId, @PathVariable UUID id,
            @RequestAttribute("userId") Long actor, @RequestBody StatusChange change) {
        return ApiResponse.success(service.changeStatus(factoryId, id, actor, change));
    }

    @GetMapping("/distribution")
    @RequireModule("quality_inspection")
    @RequirePermission({"quality:read", "quality:read_write"})
    public ApiResponse<List<DistributionRow>> distribution(@PathVariable String factoryId,
            @RequestParam(required = false) String workProcessId,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        return ApiResponse.success(service.distribution(factoryId, workProcessId, from, to));
    }

    public record EnabledItem(UUID id, String code, String name) {}
}
