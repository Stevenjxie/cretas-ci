package com.cretas.aims.i18n;

import com.cretas.aims.enums.ErrorCode;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/** The three catalogs are one contract: same keys, same placeholders, zh-CN unchanged, no Chinese elsewhere. */
class ErrorMessagesCatalogContractTest {
    private static final Pattern PLACEHOLDER = Pattern.compile("\\{(\\w+)}");
    private static final Pattern CJK = Pattern.compile("[\\u3400-\\u9fff\\uff00-\\uffef\\u3000-\\u303f]");

    /** zh-CN text of every ErrorCode as it was before the catalog existed (verbatim copy of the old enum literals). */
    private static final Map<String, String> ERROR_CODE_ZH_BEFORE_CATALOG = Map.ofEntries(
            Map.entry("SYSTEM_ERROR", "系统处理异常，请稍后重试"),
            Map.entry("SERVICE_UNAVAILABLE", "服务暂时不可用，请稍后重试"),
            Map.entry("SERVICE_TIMEOUT", "服务响应超时，请稍后重试"),
            Map.entry("CONFIG_ERROR", "系统配置异常，请联系管理员"),
            Map.entry("EXTERNAL_SERVICE_ERROR", "外部服务调用失败，请稍后重试"),
            Map.entry("UNAUTHORIZED", "请先登录"),
            Map.entry("TOKEN_INVALID", "登录已过期，请重新登录"),
            Map.entry("FORBIDDEN", "您没有执行此操作的权限"),
            Map.entry("ACCOUNT_DISABLED", "账号已被禁用，请联系管理员"),
            Map.entry("PARAM_INVALID", "请检查输入参数"),
            Map.entry("PARAM_MISSING", "缺少必要参数"),
            Map.entry("PARAM_FORMAT_ERROR", "参数格式不正确"),
            Map.entry("BUSINESS_RULE_VIOLATION", "操作不符合业务规则"),
            Map.entry("RESOURCE_NOT_FOUND", "请求的资源不存在"),
            Map.entry("RESOURCE_ALREADY_EXISTS", "资源已存在"),
            Map.entry("STATE_CONFLICT", "操作与当前状态冲突"),
            Map.entry("CONCURRENT_CONFLICT", "数据已被其他用户修改，请刷新后重试"),
            Map.entry("RATE_LIMITED", "操作过于频繁，请稍后重试"),
            Map.entry("DATABASE_ERROR", "数据服务暂时不可用"),
            Map.entry("DATA_INTEGRITY_ERROR", "数据处理异常"),
            Map.entry("DATA_QUERY_ERROR", "数据查询失败"),
            Map.entry("DATA_WRITE_ERROR", "数据保存失败"),
            Map.entry("AI_SERVICE_UNAVAILABLE", "AI服务暂时不可用"),
            Map.entry("AI_SERVICE_TIMEOUT", "AI服务响应超时"),
            Map.entry("AI_PROCESSING_ERROR", "智能处理失败，请稍后重试"),
            Map.entry("AI_INTENT_ERROR", "无法理解您的请求，请换一种方式表达"),
            Map.entry("AI_TOOL_ERROR", "操作执行失败，请稍后重试"));

    @Test
    void threeLanguagesHaveExactlyTheSameKeys() {
        Set<String> zh = ErrorMessages.keys("zh-CN");
        assertThat(zh).hasSizeGreaterThan(100);
        assertThat(ErrorMessages.keys("en-US")).as("en-US keys").isEqualTo(zh);
        assertThat(ErrorMessages.keys("it-IT")).as("it-IT keys").isEqualTo(zh);
    }

    @Test
    void placeholdersMatchAcrossLanguagesForEveryKey() {
        for (String key : ErrorMessages.keys("zh-CN")) {
            Set<String> expected = placeholders(ErrorMessages.template("zh-CN", key));
            assertThat(placeholders(ErrorMessages.template("en-US", key))).as("en-US " + key).isEqualTo(expected);
            assertThat(placeholders(ErrorMessages.template("it-IT", key))).as("it-IT " + key).isEqualTo(expected);
        }
    }

    @Test
    void englishAndItalianNeverContainChineseCharactersOrPunctuation() {
        for (String language : new String[]{"en-US", "it-IT"}) {
            for (String key : ErrorMessages.keys(language)) {
                assertThat(CJK.matcher(ErrorMessages.template(language, key)).find())
                        .as(language + " " + key).isFalse();
            }
        }
    }

    @Test
    void nonChineseTextIsNotLeftAsACopyOfTheChineseText() {
        for (String key : ErrorMessages.keys("zh-CN")) {
            String zh = ErrorMessages.template("zh-CN", key);
            if (CJK.matcher(zh).find()) {
                assertThat(ErrorMessages.template("en-US", key)).as("en-US " + key).isNotEqualTo(zh);
                assertThat(ErrorMessages.template("it-IT", key)).as("it-IT " + key).isNotEqualTo(zh);
            }
        }
    }

    @Test
    void everyErrorCodeHasThreeLanguagesAndZhIsVerbatimWhatItWasBefore() {
        Set<String> seen = new TreeSet<>();
        for (ErrorCode code : ErrorCode.values()) {
            seen.add(code.name());
            assertThat(code.getUserMessage("zh-CN")).as(code.name()).isEqualTo(ERROR_CODE_ZH_BEFORE_CATALOG.get(code.name()));
            assertThat(code.getUserMessage("en-US")).as("en " + code.name()).isNotBlank();
            assertThat(code.getUserMessage("it-IT")).as("it " + code.name()).isNotBlank();
            // No language bound: exactly the old behaviour.
            assertThat(RequestLocaleContext.isBound()).isFalse();
            assertThat(code.getUserMessage()).as("unbound " + code.name()).isEqualTo(ERROR_CODE_ZH_BEFORE_CATALOG.get(code.name()));
        }
        assertThat(seen).isEqualTo(ERROR_CODE_ZH_BEFORE_CATALOG.keySet());
    }

    @Test
    void currentRequestLanguageSelectsTheErrorCodeText() {
        try (RequestLocaleContext.Scope ignored = RequestLocaleContext.bind("it-IT")) {
            assertThat(ErrorCode.FORBIDDEN.getUserMessage()).isEqualTo(ErrorCode.FORBIDDEN.getUserMessage("it-IT"));
            assertThat(ErrorCode.FORBIDDEN.getUserMessage()).isNotEqualTo(ErrorCode.FORBIDDEN.getUserMessage("zh-CN"));
        }
        assertThat(RequestLocaleContext.isBound()).isFalse();
    }

    @Test
    void placeholdersAreFilledByNameAndValuesAreNotReinterpreted() {
        // A value that itself looks like a placeholder must come through literally.
        assertThat(ErrorMessages.textIn("it-IT", "validation.row", "row", "3", "message", "{row} l'importo"))
                .isEqualTo("Riga 3: {row} l'importo");
        assertThat(ErrorMessages.textIn("zh-CN", "validation.row", "row", "3", "message", "x")).isEqualTo("第3行：x");
    }

    private static Set<String> placeholders(String template) {
        Set<String> names = new TreeSet<>();
        Matcher m = PLACEHOLDER.matcher(template);
        while (m.find()) names.add(m.group(1));
        return names;
    }
}
