package com.cretas.aims.integration;

import com.cretas.aims.service.finance.FinanceOwnershipSql;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

class ArApOwnerSchemaContractTest {
    private static final Pattern RELATION = Pattern.compile("(?i)\\b(?:FROM|JOIN)\\s+([\\w]+)");
    private static final Pattern WHITELIST = Pattern.compile(
            "(?:\\bSet\\s*<\\s*String\\s*>\\s+\\w+\\s*=|\\bcreateOnly\\s*\\()\\s*Set\\.of\\s*\\(([^;]*?)\\)");
    private static final Pattern TABLE = Pattern.compile("\"(\\w+)\"");

    @Test
    void ledgerWhitelistsCoverEveryOwnerSubqueryEvenWithNoMatchingRows() throws Exception {
        // PostgreSQL resolves all CASE branches before evaluating any row.
        Set<String> required = RELATION.matcher(FinanceOwnershipSql.AR_AP_OWNER_T).results()
                .map(match -> match.group(1).toLowerCase(Locale.ROOT))
                .collect(Collectors.toSet());
        assertThat(required).isNotEmpty();

        int checked = 0;
        try (var paths = Files.walk(Path.of("src/test/java"))) {
            for (Path path : paths.filter(p -> p.toString().endsWith(".java")).toList()) {
                String source = Files.readString(path);
                if (!source.contains("ar_ap_transactions")) {
                    continue;
                }
                var lists = WHITELIST.matcher(source.replaceAll("(?s)/\\*.*?\\*/|//[^\\r\\n]*", ""));
                while (lists.find()) {
                    Set<String> tables = TABLE.matcher(lists.group(1)).results()
                            .map(match -> match.group(1)).collect(Collectors.toSet());
                    if (tables.contains("ar_ap_transactions")) {
                        assertThat(tables).as("%s schema whitelist", path).containsAll(required);
                        checked++;
                    }
                }
            }
        }
        assertThat(checked).as("ledger schema whitelists found").isPositive();
    }
}
