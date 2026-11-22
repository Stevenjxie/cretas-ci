package com.cretas.aims.i18n;

import com.cretas.aims.entity.FactorySettings;
import com.cretas.aims.entity.User;
import com.cretas.aims.repository.FactorySettingsRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.security.AuthenticatedActor;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class FactoryLocaleResolver {
    private final UserRepository users;
    private final FactorySettingsRepository settings;

    public String resolve(String acceptLanguage, AuthenticatedActor actor, String factoryId) {
        String requested = SupportedLocale.fromHeader(acceptLanguage);
        if (requested != null) return requested;

        String preferred = actor == null || actor.isPlatformAdmin() || actor.factoryId() == null ? null
                : users.findByIdAndFactoryId(actor.id(), actor.factoryId())
                        .map(User::getPreferredLanguage).orElse(null);
        String personal = SupportedLocale.canonical(preferred);
        return personal != null ? personal : factoryLanguage(factoryId);
    }

    /** Call once when a factory-scoped scheduled task starts. */
    public String factoryLanguage(String factoryId) {
        return SupportedLocale.factoryDefault(factoryId == null ? null : settings.findByFactoryId(factoryId)
                .map(FactorySettings::getLanguage).orElse(null));
    }
}
