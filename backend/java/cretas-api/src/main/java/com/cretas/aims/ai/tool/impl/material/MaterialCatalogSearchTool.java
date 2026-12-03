package com.cretas.aims.ai.tool.impl.material;

import com.cretas.aims.ai.tool.AbstractBusinessTool;
import com.cretas.aims.dto.common.PageRequest;
import com.cretas.aims.dto.material.RawMaterialTypeDTO;
import com.cretas.aims.service.RawMaterialTypeService;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@Component
public class MaterialCatalogSearchTool extends AbstractBusinessTool {
    private final RawMaterialTypeService materials;

    public MaterialCatalogSearchTool(RawMaterialTypeService materials) {
        this.materials = materials;
    }

    @Override public String getToolName() { return "material_catalog_search"; }

    @Override public String getDescription() {
        return "按名称或料号查本厂物料主档，返回名称、编码、分类和基本单位。查档案不要求物料有库存或入库批次。";
    }

    @Override public Map<String, Object> getParametersSchema() {
        return Map.of("type", "object", "properties", Map.of(
                "keyword", Map.of("type", "string", "description", "用户给出的物料名称或料号；保留原名称，不能替换成相似物料"),
                "page", Map.of("type", "integer", "minimum", 1, "default", 1)),
                "required", getRequiredParameters());
    }

    @Override protected List<String> getRequiredParameters() { return List.of("keyword"); }
    @Override protected List<String> validateRequiredParams(Map<String, Object> params) {
        return ReadLookupLiteral.validate(params, "keyword", super.validateRequiredParams(params));
    }
    @Override protected String getParameterQuestion(String paramName) {
        return "要查哪种物料？请提供物料名称或料号。";
    }
    @Override public AccessMode getAccessMode() { return AccessMode.READ; }
    @Override public ActionType getActionType() { return ActionType.READ; }

    @Override protected Map<String, Object> doExecute(String factoryId, Map<String, Object> params,
                                                      Map<String, Object> context) {
        String keyword = getString(params, "keyword").strip();
        PageRequest page = new PageRequest();
        page.setPage(Math.max(1, getInteger(params, "page", 1)));
        page.setSize(20);
        String original = keyword;
        String strippedFrom = null;
        var results = materials.searchMaterialTypes(factoryId, keyword, page);
        if (results.getTotalElements() == 0) {
            // 原词精确查不到时, 再去掉「物料/原料/原材料」这类品类泛词前缀重查 (「物料演示·鲜牛腱」→「演示·鲜牛腱」)。
            // 先用原词是为了不误伤名字本身以「物料」开头的档案。
            String stripped = withoutGenericCategoryPrefix(keyword);
            if (!stripped.equals(keyword)) {
                var retry = materials.searchMaterialTypes(factoryId, stripped, page);
                if (retry.getTotalElements() > 0) {
                    results = retry;
                    keyword = stripped;
                    strippedFrom = original;
                }
            }
        }
        var matches = results.getContent().stream().map(MaterialCatalogSearchTool::project).toList();
        String message = results.getTotalElements() == 0
                ? "本厂物料档案没有找到「" + keyword + "」。"
                : "本厂物料档案找到 " + results.getTotalElements() + " 条，第 " + page.getPage() + " 页：\n"
                  + matches.stream().map(match -> "%s（%s） %s %s".formatted(
                          match.name(), match.code(), match.category() == null ? "" : match.category(),
                          match.unit() == null ? "" : match.unit())).collect(Collectors.joining("\n"));
        if (strippedFrom != null) {
            message = "原词「" + strippedFrom + "」没有直接命中，按去掉品类前缀后的「" + keyword + "」查到：\n" + message;
        }
        var data = new java.util.LinkedHashMap<String, Object>();
        data.put("total", results.getTotalElements());
        data.put("page", page.getPage());
        data.put("matches", matches);
        if (strippedFrom != null) {
            data.put("searchedKeyword", keyword);
            data.put("originalKeyword", strippedFrom);
        }
        return buildSimpleResult(message, data);
    }

    private static final List<String> GENERIC_CATEGORY_PREFIXES = List.of("原材料", "原料", "物料");

    /** 去掉开头的品类泛词; 去掉后为空 (关键词本身就只是「物料」) 时原样返回。 */
    static String withoutGenericCategoryPrefix(String keyword) {
        for (String prefix : GENERIC_CATEGORY_PREFIXES) {
            if (keyword.startsWith(prefix)) {
                String rest = keyword.substring(prefix.length()).strip();
                return rest.isEmpty() ? keyword : rest;
            }
        }
        return keyword;
    }

    private static MaterialProfile project(RawMaterialTypeDTO row) {
        return new MaterialProfile(row.getName(), row.getCode(), row.getCategory(), row.getUnit());
    }

    public record MaterialProfile(String name, String code, String category, String unit) {}
}
