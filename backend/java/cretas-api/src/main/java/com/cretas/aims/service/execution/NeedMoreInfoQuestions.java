package com.cretas.aims.service.execution;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * B108: NEED_MORE_INFO 补问时, 从回复里认「缺哪个参数」和「怎么问」的唯一一处。
 *
 * <p>补问原来把回复里<b>任何</b>半角括号的内容都当成缺的参数名, 再回「请提供 xxx。」。工具自己的追问是人话,
 * 括号里是举例或说明 (「说批次号就行 (例: SL-DEMO-BATCH-V1)」「请提供工序任务ID (Long)」), 于是:
 * 工具写好的追问被整段换成「需要更多信息来完成此操作」, 追问变成「请提供 例: SL-DEMO-BATCH-V1。」;
 * 真是参数名时 (fullName、supplierId) 又把内部字段名原样念给一线用户。
 *
 * <p>这里只认形状像参数名的括号内容 (小写开头的 camelCase / snake_case), 且问法一律用中文称呼,
 * 认不出的字段不拿字段名顶替。这是参数名的形状校验与称呼映射, 不判断用户句意。
 */
public final class NeedMoreInfoQuestions {

    /** 认不出的字段的统一问法: 不外露字段名。 */
    static final String GENERIC_QUESTION = "请补充完成这次操作所需的必要信息。";

    private static final Pattern PARENTHESIZED = Pattern.compile("\\(([^)]+)\\)");
    /** 小写开头的 camelCase / snake_case 标识符; 枚举值 (MATERIAL_BATCH)、类型名 (Long)、中文说明都不是参数名。 */
    private static final Pattern PARAMETER_NAME = Pattern.compile("[a-z][A-Za-z0-9]*(_[a-z0-9]+)*");

    private static final Map<String, String> LABELS = Map.ofEntries(
            Map.entry("batchid", "批次号"),
            Map.entry("batchnumber", "批次号"),
            Map.entry("productionbatchid", "生产批次号"),
            Map.entry("quantity", "数量"),
            Map.entry("fullname", "姓名"),
            Map.entry("period", "时间段"),
            Map.entry("username", "登录用户名"),
            Map.entry("role", "角色"),
            Map.entry("phone", "手机号"),
            Map.entry("supplierid", "供应商"),
            Map.entry("suppliername", "供应商"),
            Map.entry("customerid", "客户"),
            Map.entry("customername", "客户"),
            Map.entry("productid", "产品"),
            Map.entry("producttypeid", "产品"),
            Map.entry("productname", "产品"),
            Map.entry("materialtypeid", "原材料"),
            Map.entry("materialname", "原材料"),
            Map.entry("productionplanid", "生产计划"),
            Map.entry("orderid", "订单号"),
            Map.entry("salesorderid", "订单号"),
            Map.entry("ordernumber", "订单号"),
            Map.entry("reason", "原因"),
            Map.entry("status", "状态"));

    private NeedMoreInfoQuestions() {
    }

    /** 回复里以 (参数名) 形式点出的缺失参数; 括号里不是参数名形状的 (举例、说明、枚举值) 一律不算。 */
    public static List<String> parameterNames(String message) {
        List<String> names = new ArrayList<>();
        if (message == null) {
            return names;
        }
        Matcher matcher = PARENTHESIZED.matcher(message);
        while (matcher.find()) {
            String candidate = matcher.group(1).trim();
            if (PARAMETER_NAME.matcher(candidate).matches() && !names.contains(candidate)) {
                names.add(candidate);
            }
        }
        return names;
    }

    /** 问这个参数的一句话: 中文称呼, 不带内部字段名。 */
    public static String question(String parameterName) {
        String key = key(parameterName);
        if (key.contains("quantity")) {
            return "请问数量是多少？";
        }
        if (key.contains("date")) {
            return "请问日期是？格式：yyyy-MM-dd";
        }
        String label = knownLabel(key);
        return label == null ? GENERIC_QUESTION : "请提供" + label + "。";
    }

    /** 参数收集会话里给人看的称呼; 认不出的统称「必要信息」。 */
    public static String label(String parameterName) {
        String key = key(parameterName);
        if (key.contains("date")) {
            return "日期";
        }
        String label = knownLabel(key);
        return label == null ? "必要信息" : label;
    }

    private static String knownLabel(String key) {
        String label = LABELS.get(key);
        return label == null && key.contains("batchid") ? "批次号" : label;
    }

    private static String key(String parameterName) {
        return parameterName == null ? "" : parameterName.replace("_", "").toLowerCase(java.util.Locale.ROOT);
    }
}
