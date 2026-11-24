package com.cretas.aims.config;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Syntax that delimits a target independently of the entity catalog. */
public final class NamedReadPhrases {
    private static final String POLITE = "(?:(?:请帮我|请|帮我|给我)\\h*)?";
    private static final String QUERY_VERB = "(?:查询|查看|搜索|查(?:一下|一查|查)|看(?:一下|一看|看|下))";
    private static final String READ = "(?:请问|" + POLITE + "(?:" + QUERY_VERB + "|查|看))\\h*";
    private static final Pattern EXPLICIT_READ_START = Pattern.compile(
            "^(?:请问\\h*)?" + POLITE + QUERY_VERB);
    private static final String MATERIAL = "(?:原材料|物料|原料)";
    private static final String CUSTOMER = "客户";
    private static final String END = "(?:是什么|呢)?[？?。！!]*";
    private static final String CUSTOMER_END = "(?:\\h*[,，]\\h*(?:有同名的)?(?:请)?(?:全部|都)列出(?:来)?)?" + END;
    private static final String TARGET = "([^\\r\\n，,。？?；;、]{1,120}?)";
    private static final String NAME_MARKER = "(?:名称为|名为|名叫|叫做|叫)\\h*[:：]?\\h*";
    private static final String MARKER = "(?:" + NAME_MARKER + "|(?:编号为|编号|编码为|编码)\\h*[:：]?\\h*)";
    private static final String QUOTED_NAME =
            "“([^“”\\r\\n]+)”|「([^「」\\r\\n]+)」|\"([^\"\\r\\n]+)\"|『([^『』\\r\\n]+)』|‘([^‘’\\r\\n]+)’";
    private static final Pattern QUOTED = Pattern.compile(QUOTED_NAME);
    private static final Pattern NEXT_QUOTED_TARGET = Pattern.compile("\\h*(?:和|与|及|、)\\h*(?:" + QUOTED_NAME + ")");
    private static final Pattern QUOTED_MATERIAL_TARGET = quotedTarget(MATERIAL);
    private static final Pattern QUOTED_CUSTOMER_TARGET = quotedTarget(CUSTOMER);
    private static final Pattern MARKED = Pattern.compile("^" + MARKER + TARGET + "$");
    private static final Pattern MATERIAL_SHORTCUT = archivePrefix(READ, MATERIAL, END);
    private static final Pattern CUSTOMER_SHORTCUT = archivePrefix(READ, CUSTOMER, END);
    private static final Pattern MATERIAL_PREFIX = archivePrefix("(?:" + READ + ")?", MATERIAL, END);
    private static final Pattern CUSTOMER_PREFIX = archivePrefix("(?:" + READ + ")?", CUSTOMER, CUSTOMER_END);
    private static final Pattern MATERIAL_OBJECT = archiveObject(MATERIAL, END);
    private static final Pattern CUSTOMER_OBJECT = archiveObject(CUSTOMER, CUSTOMER_END);
    private static final Pattern GROUP_SCOPE = Pattern.compile(
            "(?:(?:本厂|全厂|所有|全部|现有|当前|各类|各个|每个|仓库(?:里|内)?|的)\\h*)+");
    private static final Pattern EXPLICIT_TARGET = Pattern.compile("^(?:" + READ + ")?(?:" + MATERIAL + "|" + CUSTOMER + ")?\\h*(?>" + MARKER + ")" + TARGET
            + "(?=\\h*(?:的|[,，。？?；;、]|$)|\\h*(?:原材料|原料|物料|客户|库存|批次|资料|档案)[？?。！!]*$)");

    private NamedReadPhrases() {
    }

    public static boolean hasExplicitReadVerb(String input) {
        return input != null && EXPLICIT_READ_START.matcher(input.strip()).find();
    }

    public enum Domain {
        MATERIAL, CUSTOMER
    }

    public record ArchiveTarget(String name, boolean explicit, boolean objectFirst) {
        public boolean canReportMissing() {
            return explicit || (objectFirst && !GROUP_SCOPE.matcher(name).matches());
        }
    }

    /** A shortcut requires this whole syntax and an exact match of the entire argument. */
    public static Optional<ArchiveTarget> shortcutTarget(String input, Domain domain) {
        return target(domain == Domain.MATERIAL ? MATERIAL_SHORTCUT : CUSTOMER_SHORTCUT, input)
                .map(value -> archiveArgument(value, false));
    }

    public static Optional<ArchiveTarget> archiveTarget(String input, Domain domain) {
        return target(domain == Domain.MATERIAL ? MATERIAL_PREFIX : CUSTOMER_PREFIX, input)
                .map(value -> archiveArgument(value, false))
                .or(() -> target(domain == Domain.MATERIAL ? MATERIAL_OBJECT : CUSTOMER_OBJECT, input)
                        .map(value -> archiveArgument(value, true)));
    }

    public static List<String> explicitNames(String input, Domain domain) {
        if (input == null) return List.of();
        Pattern quotedTarget = domain == Domain.MATERIAL ? QUOTED_MATERIAL_TARGET : QUOTED_CUSTOMER_TARGET;
        String text = input.strip();
        Matcher quote = quotedTarget.matcher(text);
        if (quote.lookingAt()) {
            var names = new ArrayList<String>();
            quotedName(quote).ifPresent(names::add);
            Matcher next = NEXT_QUOTED_TARGET.matcher(text).region(quote.end(), text.length());
            while (next.lookingAt()) {
                quotedName(next).ifPresent(names::add);
                next.region(next.end(), text.length());
            }
            return names.stream().distinct().toList();
        }
        Matcher marked = EXPLICIT_TARGET.matcher(withoutQuotedValues(input).strip());
        return marked.find() && !marked.group(1).isBlank() ? List.of(marked.group(1).strip()) : List.of();
    }

    public static String withoutQuotedValues(String input) {
        // Leave a boundary so names on opposite sides of a quoted filter can't be joined.
        return input == null ? null : QUOTED.matcher(input).replaceAll("，");
    }

    private static Pattern quotedTarget(String domain) {
        String start = "(?:" + READ + "|" + POLITE + "(?:列出|列一下|查找|找一下|找)\\h*)?";
        String name = "(?:" + QUOTED_NAME + ")";
        return Pattern.compile(start + "(?:(?:" + domain + "\\h*(?:" + MARKER + ")?|" + NAME_MARKER + ")" + name
                + "|" + name + "(?=\\h*(?:这家|这种|这个)" + domain + "))");
    }

    private static ArchiveTarget archiveArgument(String argument, boolean objectFirst) {
        Matcher quote = QUOTED.matcher(argument);
        if (quote.matches()) return new ArchiveTarget(quotedName(quote).orElse(""), true, objectFirst);
        Matcher marked = MARKED.matcher(argument);
        if (marked.matches()) {
            String name = marked.group(1).strip();
            Matcher quotedMarker = QUOTED.matcher(name);
            if (quotedMarker.matches()) name = quotedName(quotedMarker).orElse("");
            return new ArchiveTarget(name, true, objectFirst);
        }
        return new ArchiveTarget(argument, false, objectFirst);
    }

    private static Optional<String> quotedName(Matcher matcher) {
        for (int i = 1; i <= matcher.groupCount(); i++) {
            if (matcher.group(i) != null) return Optional.of(matcher.group(i).strip()).filter(s -> !s.isEmpty());
        }
        return Optional.empty();
    }

    private static Optional<String> target(Pattern pattern, String input) {
        if (input == null) return Optional.empty();
        Matcher match = pattern.matcher(input.strip());
        return match.matches() ? Optional.of(match.group(1).strip()).filter(s -> !s.isEmpty()) : Optional.empty();
    }

    private static Pattern archivePrefix(String read, String domain, String ending) {
        return Pattern.compile(read + domain + "\\h*" + TARGET + "\\h*(?:的)?\\h*(?:档案|资料)" + ending);
    }

    private static Pattern archiveObject(String domain, String ending) {
        return Pattern.compile("(?:" + READ + ")?" + TARGET + "\\h*的\\h*" + domain + "\\h*(?:的)?\\h*(?:档案|资料)" + ending);
    }
}
