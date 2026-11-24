package com.cretas.aims.config;

import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Whole-question patterns whose qualifiers are handled by the matching read tool. */
public final class BusinessQueryPhrases {

    private static final String END = "[？?。！!]*";
    private static final Pattern ORDER_PROGRESS = Pattern.compile(
            "(?:请|帮我)?(?:查(?:一下)?|看(?:一下)?)?\\h*(?:销售)?(?:订单|单号)?\\h*"
                    + "((?:[A-Z0-9]+-)*SO-[A-Z0-9]+(?:-[A-Z0-9]+)*)\\h*[,，]?\\h*"
                    + "(?:这[一笔张个]?单|这个订单|订单)?\\h*(?:到哪(?:儿|里)?了|到哪一步了|进度(?:怎么样)?|状态(?:怎么样)?)" + END,
            Pattern.CASE_INSENSITIVE);
    private static final Pattern PRODUCTION_DEMAND = Pattern.compile(
            "(?:(?:现在|今天|当前)\\h*)?(?:应该|该|要)\\h*排(?:产)?什么\\h*[,，、]\\h*排(?:产)?多少"
                    + "(?:[，,。？?\\h]*(?:这几(?:个|款)产品)?\\h*排产\\h*(?:各)?(?:需要|要)多少人\\h*[,，、]\\h*(?:排)?几(?:个)?班)?" + END);
    private static final Pattern COST_COMPOSITION = Pattern.compile(
            "([\\p{L}\\p{N}·・._（）()\\h-]{2,80}?)\\h*(?:的)?\\h*成本(?:是)?(?:怎么构成(?:的)?|构成是什么|怎么算(?:的)?)" + END);
    private static final Pattern NON_PRODUCT = Pattern.compile(
            "顺便|另外|然后|并且|同时|对比|比较|以及|操作|教程|功能|系统|修改|设置|调整|录入|更新|删除"
                    + "|全厂|全部|所有|每个|各个|最近|过去|上周|本周|上月|本月|这个月|去年|今年|今天|昨天"
                    + "|什么产品|哪些产品|哪个产品|帮我|请问|请帮|如何|怎么"
                    + "|[0-9一二两三四五六七八九十](?:年|月|日|天)");
    private static final String EXPIRY_WITHIN_DAYS =
            "(\\d{1,4}|[一二两三四五六七八九十]{1,3})\\h*天\\h*内\\h*(?:到期|过期)的";
    private static final Pattern EXPIRY_LIST = Pattern.compile(
            "(?:需要[，,]\\h*)?(?:(?:请|帮我)?查(?:看|一下)?\\h*)?(?:未来\\h*)?"
                    + EXPIRY_WITHIN_DAYS + "(?:原料|物料|原材料)?批次(?:有哪些)?" + END);
    private static final String WEEK_EXPIRY = "(?:这周|本周)\\h*(?:还?有)?哪些(?:原料|物料|原材料)\\h*(?:快|即将|要)(?:过期|到期)(?:了)?";
    private static final Pattern EXPIRY_WEEK = Pattern.compile(WEEK_EXPIRY + END);
    private static final Pattern EXPIRY_DISPOSAL = Pattern.compile(
            WEEK_EXPIRY + "[？?，,。\\h]+(?:该|应该|要)?怎么处理" + END);
    private static final Pattern RECEIPT_ZH = Pattern.compile(
            "(今天|昨天|前天|本周|上周|本月|上月|上个月|\\d{4}-\\d{2}-\\d{2})入库的(?:原料|物料)批次" + END);
    private static final Pattern RECEIPT_EN = Pattern.compile(
            "(?:raw material|material) batches received (today|yesterday|this week|last week|this month|last month)" + END,
            Pattern.CASE_INSENSITIVE);
    private static final Pattern RECEIPT_IT = Pattern.compile(
            "lotti di materie prime ricevuti (oggi|ieri|questa settimana|la settimana scorsa|questo mese|il mese scorso)" + END,
            Pattern.CASE_INSENSITIVE);
    private static final String LOOKUP = "(?:(?:请(?:帮我)?|帮我|给我)\\h*)?(?:(?:查询|查看|查一下|看一下|查|看)\\h*)?";
    private static final Pattern QUANTITY_RANKING = Pattern.compile(
            LOOKUP + "(?:(?:本月|上个月|上月|这个月|当月|本周|这周|上周|今年|去年|近\\h*\\d+\\h*天)的?\\h*)?"
                    + "产品销售(?:排行|排名)\\h*[,，]?\\h*按(?:销售)?(?:数量|销量|件数)(?:排序|排)"
                    + "(?:\\h*[,，]?\\h*不按(?:销售)?金额(?:排)?)?(?:\\h*[,，]?\\h*有哪些)?" + END);

    private BusinessQueryPhrases() {
    }

    public static Optional<String> intentCode(String input) {
        String text = input.strip();
        if (salesOrderNumber(text).isPresent()) return Optional.of("ORDER_STATUS");
        if (productionDemandQuestion(text)) return Optional.of("PRODUCTION_DEMAND_ANALYSIS");
        if (EXPIRY_DISPOSAL.matcher(text).matches()) return Optional.of("MATERIAL_DISPOSAL_RECOMMENDATION");
        if (EXPIRY_LIST.matcher(text).matches() || EXPIRY_WEEK.matcher(text).matches()) {
            return Optional.of("MATERIAL_EXPIRING_ALERT");
        }
        if (QUANTITY_RANKING.matcher(text).matches()) return Optional.of("PRODUCT_PRODUCT_SALES_RANKING");
        if (materialReceiptDate(text).isPresent()) {
            return Optional.of("MATERIAL_BATCH_QUERY");
        }
        return Optional.empty();
    }

    public static Optional<String> materialReceiptDate(String input) {
        return argument(RECEIPT_ZH, input).or(() ->
                argument(RECEIPT_EN, input).or(() -> argument(RECEIPT_IT, input))
                        .map(value -> switch (value.toLowerCase(java.util.Locale.ROOT)) {
                            case "today", "oggi" -> "今天";
                            case "yesterday", "ieri" -> "昨天";
                            case "this week", "questa settimana" -> "本周";
                            case "last week", "la settimana scorsa" -> "上周";
                            case "this month", "questo mese" -> "本月";
                            case "last month", "il mese scorso" -> "上月";
                            default -> throw new IllegalArgumentException(value);
                        }));
    }


    public static Optional<String> salesOrderNumber(String input) {
        return argument(ORDER_PROGRESS, input);
    }

    public static boolean productionDemandQuestion(String input) {
        return input != null && PRODUCTION_DEMAND.matcher(input.strip()).matches();
    }

    public static Optional<String> costProductName(String input) {
        return argument(COST_COMPOSITION, input)
                .filter(name -> !name.isBlank() && !NON_PRODUCT.matcher(name).find());
    }

    private static Optional<String> argument(Pattern pattern, String input) {
        if (input == null) return Optional.empty();
        Matcher matcher = pattern.matcher(input.strip());
        return matcher.matches() ? Optional.of(matcher.group(1).strip()) : Optional.empty();
    }
}
