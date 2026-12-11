package com.cretas.aims.service.smartbi.impl;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** B664 r4: model text with traditional-only characters must never reach the user. */
class SmartBIAnswerScriptContractTest {
    @Test
    void detectsTraditionalOnlyHanAndAcceptsSimplifiedText() {
        assertThat(SmartBIServiceImpl.hasTraditionalOnlyHan("请确认上传了2026年10月销售员报表。")).isFalse();
        assertThat(SmartBIServiceImpl.hasTraditionalOnlyHan("目前只有1位销售员数据，請確認上傳了報表。")).isTrue();
        assertThat(SmartBIServiceImpl.hasTraditionalOnlyHan("Top 3, 12,800.00 元")).isFalse();
        assertThat(SmartBIServiceImpl.hasTraditionalOnlyHan(null)).isFalse();
    }
}
