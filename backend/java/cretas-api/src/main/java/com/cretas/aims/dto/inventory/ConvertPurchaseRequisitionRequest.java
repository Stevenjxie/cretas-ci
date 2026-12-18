package com.cretas.aims.dto.inventory;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Size;
import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/** Request for converting an approved purchase requisition to a PO. */
@Data
public class ConvertPurchaseRequisitionRequest {
    @Size(max = 191, message = "供应商ID长度不能超过191个字符")
    private String supplierId;

    /** Optional per-line choices; omitted for legacy requests. */
    @Valid
    @com.fasterxml.jackson.annotation.JsonAlias("items")
    private List<LineSelection> itemSelections = new ArrayList<>();

    @Data
    public static class LineSelection {
        /** Zero-based index in the approved requisition requestedItems array. */
        @com.fasterxml.jackson.annotation.JsonAlias({"lineIndex", "index"})
        private Integer itemIndex;
        private String materialTypeId;
        @Size(max = 64, message = "供应关系ID长度不能超过64个字符")
        private String supplierMaterialId;
        @Size(max = 64, message = "采购包装规格ID长度不能超过64个字符")
        private String purchasePackagingSpecId;
        @Size(max = 36, message = "原料包装规格ID长度不能超过36个字符")
        private String materialPackagingSpecId;
    }
}
