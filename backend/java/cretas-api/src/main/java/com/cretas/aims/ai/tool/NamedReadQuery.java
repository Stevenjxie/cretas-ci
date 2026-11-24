package com.cretas.aims.ai.tool;

import com.cretas.aims.config.NamedReadPhrases;
import com.cretas.aims.service.entity.FactoryEntityResolver.ReadCatalog;
import com.cretas.aims.service.entity.FactoryEntityResolver.Resolution;

import java.util.List;

/** Selects names using the current read catalog or a syntactically delimited target. */
public record NamedReadQuery(boolean archive, List<Resolution> targets) {
    public static NamedReadQuery resolve(String input, NamedReadPhrases.Domain domain, ReadCatalog catalog) {
        var archiveTarget = NamedReadPhrases.archiveTarget(input, domain);
        if (archiveTarget.isPresent()) {
            var target = archiveTarget.get();
            var resolution = target.explicit() ? catalog.resolveExplicit(target.name()) : catalog.resolveExact(target.name());
            if (!resolution.matches().isEmpty() || target.canReportMissing()) {
                return new NamedReadQuery(true, List.of(resolution));
            }
            // An archive of a related object can contain an entity name without requesting that entity's archive.
            return new NamedReadQuery(false, List.of());
        }
        var explicit = NamedReadPhrases.explicitNames(input, domain);
        return new NamedReadQuery(false, explicit.isEmpty()
                ? catalog.mentioned(NamedReadPhrases.withoutQuotedValues(input))
                : explicit.stream().map(catalog::resolveExplicit).toList());
    }
}
