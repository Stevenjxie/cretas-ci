package com.cretas.aims.i18n;

import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.StringJoiner;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * 系统自己生成、给人看的文案（通知、导出）的消息目录。
 *
 * <p>资源在 {@code i18n/<bundle>_<locale>.properties}（UTF-8），占位符 {@code {0}}、{@code {1}}…
 * 用简单替换，不走 MessageFormat（意大利语撇号会被它吞掉）。数字、日期由调用方先格式化成字符串。
 * 目录、词条或插值失败时先试 zh-CN，再使用独立于目录的正文保留业务参数。
 * 用户/客户自由文本（备注、产品名、批号…）只作为参数原样传入，不在这里翻译。
 */
@Slf4j
public final class OutputMessages {
    private static final Map<String, Properties> CACHE = new ConcurrentHashMap<>();

    private OutputMessages() {
    }

    /** A structured parameter can recover its business fields without the message catalogs. */
    public interface StructuredArgument extends Function<String, String> {
        String fallback();
    }

    public static String render(String bundle, String language, String key, Object... args) {
        String lang = SupportedLocale.factoryDefault(language);
        String localized = tryRender(bundle, lang, key, args);
        if (localized != null) return localized;
        if (!SupportedLocale.DEFAULT.equals(lang)) {
            String chinese = tryRender(bundle, SupportedLocale.DEFAULT, key, args);
            if (chinese != null) return chinese;
        }
        return fallback(bundle, key, args);
    }

    private static String tryRender(String bundle, String language, String key, Object[] args) {
        try {
            return renderInLanguage(bundle, language, key, args);
        } catch (RuntimeException e) {
            log.warn("通知文案渲染失败: bundle={}, key={}, language={}", bundle, key, language, e);
            return null;
        }
    }

    /** A nested fragment uses the outer render's language and lets the outer render handle failures. */
    static String renderInLanguage(String bundle, String language, String key, Object... args) {
        String template = load(bundle, language).getProperty(key);
        if (template == null) {
            throw new IllegalStateException("缺少消息目录键: " + bundle + "/" + key);
        }
        String rendered = substitute(template, args, language);
        if (rendered.codePoints().allMatch(c -> Character.isWhitespace(c) || Character.isSpaceChar(c))) {
            throw new IllegalStateException("消息文案为空: " + bundle + "/" + key);
        }
        return rendered;
    }

    public static boolean has(String bundle, String language, String key) {
        return template(bundle, language, key) != null;
    }

    /** 测试用：返回某语言目录里的全部键。 */
    public static Set<String> keys(String bundle, String language) {
        return inspectCatalog(bundle, language).stringPropertyNames();
    }

    public static String template(String bundle, String language, String key) {
        return inspectCatalog(bundle, language).getProperty(key);
    }

    private static Properties inspectCatalog(String bundle, String language) {
        try {
            return load(bundle, SupportedLocale.factoryDefault(language));
        } catch (RuntimeException e) {
            log.warn("通知目录读取失败: bundle={}, language={}", bundle, language, e);
            return new Properties();
        }
    }

    private static String fallback(String bundle, String key, Object[] args) {
        StringJoiner details = new StringJoiner(" / ");
        if (args != null) {
            for (Object arg : args) {
                if (arg == null) continue;
                try {
                    if (arg instanceof StructuredArgument structured) {
                        String value = structured.fallback();
                        if (!value.isBlank()) details.add(value);
                    } else if (!(arg instanceof Function<?, ?>)) {
                        details.add(String.valueOf(arg));
                    }
                } catch (RuntimeException e) {
                    log.warn("无法读取通知兜底参数: bundle={}, key={}", bundle, key, e);
                }
            }
        }
        String message = "通知文案暂不可用 [" + bundle + "/" + key + "]";
        return details.length() == 0 ? message : message + " " + details;
    }

    private static String substitute(String template, Object[] args, String lang) {
        StringBuilder out = new StringBuilder(template.length() + 16);
        for (int i = 0; i < template.length(); i++) {
            char c = template.charAt(i);
            if (c == '{') {
                int close = template.indexOf('}', i);
                if (close > i + 1) {
                    String idx = template.substring(i + 1, close);
                    if (idx.chars().allMatch(Character::isDigit)) {
                        int n = Integer.parseInt(idx);
                        if (args == null || n >= args.length) {
                            throw new IllegalArgumentException("缺少消息参数 {" + n + "}");
                        }
                        out.append(argText(args[n], lang));
                        i = close;
                        continue;
                    }
                }
            }
            out.append(c);
        }
        return out.toString();
    }

    /** 参数可以是 {@code Function<String,?>}：按渲染语言延迟求值（参数本身也是系统文案时用）。 */
    @SuppressWarnings("unchecked")
    private static String argText(Object arg, String lang) {
        if (arg instanceof Function<?, ?> f) {
            arg = ((Function<String, ?>) f).apply(lang);
        }
        return String.valueOf(arg);
    }

    private static Properties load(String bundle, String language) {
        return CACHE.computeIfAbsent(bundle + "_" + language, name -> {
            Properties props = new Properties();
            String path = "i18n/" + name + ".properties";
            try (InputStream in = OutputMessages.class.getClassLoader().getResourceAsStream(path)) {
                if (in == null) throw new IllegalStateException("缺少消息目录文件: " + path);
                props.load(new InputStreamReader(in, StandardCharsets.UTF_8));
            } catch (IOException e) {
                throw new IllegalStateException("读取消息目录失败: " + path, e);
            }
            return props;
        });
    }
}
