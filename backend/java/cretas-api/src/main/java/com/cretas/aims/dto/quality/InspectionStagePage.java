package com.cretas.aims.dto.quality;

import com.cretas.aims.dto.common.PageResponse;
import org.springframework.beans.BeanUtils;

import java.util.Map;

public final class InspectionStagePage extends PageResponse<Map<String, Object>> {
    private final Map<String, Long> stageCounts;

    public InspectionStagePage(PageResponse<Map<String, Object>> page, Map<String, Long> stageCounts) {
        BeanUtils.copyProperties(page, this);
        this.stageCounts = Map.copyOf(stageCounts);
    }

    public Map<String, Long> getStageCounts() {
        return stageCounts;
    }
}
