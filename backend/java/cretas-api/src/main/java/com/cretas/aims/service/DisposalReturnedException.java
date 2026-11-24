package com.cretas.aims.service;

import com.cretas.aims.exception.BusinessException;

/** 报损审批拦下并把申请退回改量: 拒绝的是审批, 退回状态要提交 ({@code noRollbackFor})。 */
public class DisposalReturnedException extends BusinessException {

    public DisposalReturnedException(String message) {
        super(409, message);
    }
}
