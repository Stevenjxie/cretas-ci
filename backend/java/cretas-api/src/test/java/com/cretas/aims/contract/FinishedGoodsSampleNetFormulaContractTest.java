package com.cretas.aims.contract;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 成品实物余量 / 可用量的每一处读数都要扣抽样消耗净额 (PROTO-QC-SAMPLE-CONSUMPTION)。
 *
 * <p>JPQL / 原生 SQL 没法调 {@code FinishedGoodsBatch.physicalBalance()}, 只能各写一遍公式, 所以逐处钉住:
 * 写了「产量 − 已发货」就必须接「− 抽样消耗」; Java 侧不许再手写「产量 − 已发货」, 一律走实体上的方法。
 */
@DisplayName("成品可用量的每一处公式都扣抽样消耗")
class FinishedGoodsSampleNetFormulaContractTest {

    private static final Pattern JPQL = Pattern.compile("\\b([a-z])\\.producedQuantity\\s*-\\s*\\1\\.shippedQuantity");
    private static final Pattern JPQL_NET = Pattern.compile(
            "\\b([a-z])\\.producedQuantity\\s*-\\s*\\1\\.shippedQuantity\\s*-\\s*\\1\\.sampleConsumedQuantity");
    private static final Pattern HAND_WRITTEN = Pattern.compile(
            "getProducedQuantity\\(\\)[^;{}]{0,160}?subtract\\([^;{}]{0,160}?getShippedQuantity\\(\\)");
    // #2275 起 Python 不再 COALESCE 发货量 (空值作为缺口披露), 两种写法都认
    private static final String PYTHON_GROSS =
            "fgb\\.produced_quantity\\s*-\\s*(?:COALESCE\\(fgb\\.shipped_quantity, 0\\)|fgb\\.shipped_quantity)";
    private static final Pattern PYTHON = Pattern.compile(PYTHON_GROSS);
    private static final Pattern PYTHON_NET = Pattern.compile(PYTHON_GROSS + "\\s*-\\s*fgb\\.sample_consumed_quantity");

    @Test
    void everyJpqlFormulaSubtractsTheSampleNet() throws IOException {
        List<String> missing = new ArrayList<>();
        int total = 0;
        for (Path file : sources(Path.of("src/main/java"), ".java")) {
            String text = read(file);
            int raw = count(JPQL, text);
            total += raw;
            if (count(JPQL_NET, text) != raw) {
                missing.add(file + ": " + raw + " 处公式, 扣抽样的 " + count(JPQL_NET, text) + " 处");
            }
        }
        assertThat(missing).isEmpty();
        // 仪器活着: 仓储 34 处 + 冷链候选 1 处 + 财审成品预留候选锁查询 1 处。
        assertThat(total).isEqualTo(36);
    }

    @Test
    void javaNeverSubtractsShippedFromProducedByHand() throws IOException {
        List<String> found = new ArrayList<>();
        for (Path file : sources(Path.of("src/main/java"), ".java")) {
            Matcher matcher = HAND_WRITTEN.matcher(read(file));
            while (matcher.find()) {
                found.add(file.getFileName() + ": " + matcher.group().replaceAll("\\s+", " "));
            }
        }
        // 唯一例外是原生投影行 (不是实体), 它自己接着减 sampled
        assertThat(found).singleElement().asString().startsWith("SupplyImpactBoxExposureService.java");
        assertThat(read(Path.of("src/main/java/com/cretas/aims/service/supplyimpact/SupplyImpactBoxExposureService.java")))
                .contains("row.getProducedQuantity().subtract(row.getShippedQuantity()).subtract(sampled)");
        assertThat(HAND_WRITTEN.matcher("b.getProducedQuantity().subtract(nz(b.getShippedQuantity()))").find())
                .as("阳性对照").isTrue();
    }

    @Test
    void pythonReadsTheSampleNetToo() throws IOException {
        String text = read(Path.of("../../python/smartbi/services/factory_charts/trusted_business_sources.py"));
        // 性质: 每一处「产量 - 发货」都同时扣抽样。#2275 删掉了只做 > 0 过滤的那一处, 现为 1 处
        assertThat(count(PYTHON, text)).isEqualTo(1).isEqualTo(count(PYTHON_NET, text));
        assertThat(count(PYTHON_NET, "fgb.produced_quantity - fgb.shipped_quantity - fgb.reserved_quantity"))
                .as("阴性对照: 不扣抽样的公式不能算进 NET").isZero();
    }

    private static List<Path> sources(Path root, String suffix) throws IOException {
        try (Stream<Path> files = Files.walk(root)) {
            return files.filter(p -> p.toString().endsWith(suffix)).toList();
        }
    }

    private static String read(Path file) throws IOException {
        // 相邻字符串字面量拼接 ("…" + "…") 不影响公式: 每条公式都在同一个字面量里
        return Files.readString(file, StandardCharsets.UTF_8);
    }

    private static int count(Pattern pattern, String text) {
        Matcher matcher = pattern.matcher(text);
        int n = 0;
        while (matcher.find()) {
            n++;
        }
        return n;
    }
}
