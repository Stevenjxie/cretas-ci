package com.cretas.aims.ai.tool;

import com.cretas.aims.config.NamedReadPhrases;
import com.cretas.aims.service.entity.FactoryEntityResolver.ReadCatalog;
import com.cretas.aims.service.entity.FactoryEntityResolver.Resolution;

import java.util.List;

/** Selects names using the current read catalog or a syntactically delimited target. */
public record NamedReadQuery(boolean archive, List<Resolution> targets) {
    public static boolean hasArchiveTarget(String input, NamedReadPhrases.Domain domain) {
        return input != null && NamedReadPhrases.archiveTarget(input, domain).isPresent();
    }

    public static NamedReadQuery resolve(String input, NamedReadPhrases.Domain domain, ReadCatalog catalog) {
        var archiveTarget = NamedReadPhrases.archiveTarget(input, domain);
        var explicit = NamedReadPhrases.explicitNames(input, domain);
        if (archiveTarget.isPresent() && (archiveTarget.get().canReportMissing() || explicit.isEmpty())) {
            var target = archiveTarget.get();
            var resolution = target.explicit() ? catalog.resolveExplicit(target.name()) : catalog.resolveExact(target.name());
            if (!resolution.matches().isEmpty() || target.canReportMissing()) {
                return new NamedReadQuery(true, List.of(resolution));
            }
            // An archive of a related object can contain an entity name without requesting that entity's archive.
            return new NamedReadQuery(false, List.of());
        }
        return new NamedReadQuery(false, explicit.isEmpty()
                ? catalog.mentioned(NamedReadPhrases.withoutQuotedValues(input))
                : explicit.stream().map(catalog::resolveExplicit).toList());
    }

    /**
     * 原话已给出 {@link #resolve} 不论查没查到都会产出目标的名字: 可报缺失的档案目标, 或明确点名。
     * 与 {@link #resolve} 同一判据; 不满足时 resolve 查不到会给空目标, 调用方不能指望它挡住「列全表」。
     */
    public static boolean reportsMissingTarget(String input, NamedReadPhrases.Domain domain) {
        if (input == null || input.isBlank()) return false;
        return NamedReadPhrases.archiveTarget(input, domain)
                        .filter(NamedReadPhrases.ArchiveTarget::canReportMissing).isPresent()
                || !NamedReadPhrases.explicitNames(input, domain).isEmpty();
    }
}
