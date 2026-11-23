package com.cretas.aims.i18n;

/**
 * 一条系统通知的文案引用：键 + 参数。标题取 {@code <key>.title}，正文取 {@code <key>.body}，
 * 在发送时按收件语言渲染后落库（历史已发通知不动）。
 */
public record NotificationText(String key, Object... args) {
    public static final String BUNDLE = "notification";

    public static NotificationText of(String key, Object... args) {
        return new NotificationText(key, args);
    }

    public String title(String language) {
        return OutputMessages.render(BUNDLE, language, key + ".title", args);
    }

    public String body(String language) {
        return OutputMessages.render(BUNDLE, language, key + ".body", args);
    }

    /** 按渲染语言延迟取一个公用词（{@code word.<name>}），用作其它文案的参数。 */
    public static java.util.function.Function<String, String> word(String name) {
        return lazy("word." + name);
    }

    /** 按渲染语言延迟渲染一个片段键，用作其它文案的参数。 */
    public static java.util.function.Function<String, String> lazy(String key, Object... args) {
        return lang -> OutputMessages.renderInLanguage(BUNDLE, lang, key, args);
    }
}
