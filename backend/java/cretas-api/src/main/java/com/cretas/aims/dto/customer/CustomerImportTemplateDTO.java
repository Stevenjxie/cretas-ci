package com.cretas.aims.dto.customer;

import com.alibaba.excel.annotation.ExcelProperty;

/** 客户空白导入模板，列序与客户导出文件兼容。 */
public class CustomerImportTemplateDTO {
    @ExcelProperty(value = "客户编码", index = 0) private String customerCode;
    @ExcelProperty(value = "客户名称", index = 1) private String name;
    @ExcelProperty(value = "客户类型", index = 2) private String type;
    @ExcelProperty(value = "所属行业", index = 3) private String industry;
    @ExcelProperty(value = "联系人", index = 4) private String contactPerson;
    @ExcelProperty(value = "联系电话", index = 5) private String phone;
    @ExcelProperty(value = "电子邮箱", index = 6) private String email;
    @ExcelProperty(value = "收货地址", index = 7) private String shippingAddress;
    @ExcelProperty(value = "付款条款", index = 8) private String paymentTerms;
    @ExcelProperty(value = "信用额度", index = 9) private String creditLimit;
    @ExcelProperty(value = "当前余额（请留空，通过余额调整申请）", index = CustomerExportDTO.CURRENT_BALANCE_COLUMN)
    private String currentBalance;
    @ExcelProperty(value = "评级", index = 11) private String rating;
    @ExcelProperty(value = "状态", index = 12) private String status;
    @ExcelProperty(value = "创建时间", index = 13) private String createdAt;
}
