package com.cretas.aims.client;

import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.PlatformRoleBoundary;
import okhttp3.Request;

import java.io.IOException;
import java.util.Locale;
import java.util.regex.Pattern;

/** Identity established by Java authentication, using the Python internal-header contract. */
public record PythonAnalysisIdentity(String factoryId, String role, String userId) {
    public static final String SYSTEM_ROLE = "system";
    private static final Pattern HEADER_VALUE = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$");

    public static PythonAnalysisIdentity forFactory(String factoryId) throws IOException {
        if (!valid(factoryId)) {
            throw new IOException("Missing or invalid analysis factory");
        }
        AuthenticatedActor actor = AuthenticatedActor.fromCurrentExecution()
                .orElseThrow(() -> new IOException("Authenticated analysis actor required"));
        return resolve(factoryId, actor);
    }

    public static PythonAnalysisIdentity forJob(String factoryId) throws IOException {
        if (!valid(factoryId)) {
            throw new IOException("Missing or invalid analysis factory");
        }
        return new PythonAnalysisIdentity(factoryId, SYSTEM_ROLE, null);
    }

    static PythonAnalysisIdentity forCurrentExecution() throws IOException {
        AuthenticatedActor actor = AuthenticatedActor.fromCurrentExecution().orElse(null);
        return actor == null ? new PythonAnalysisIdentity(null, SYSTEM_ROLE, null) : resolve(null, actor);
    }

    private static PythonAnalysisIdentity resolve(String target, AuthenticatedActor actor) throws IOException {
        String factory = actor.factoryId();
        if (actor.isPlatformAdmin()) {
            // Platform actions resolve the target factory at the authorized service entry.
            // Preserve the role but never map a platform account to a factory users.id.
            return new PythonAnalysisIdentity(target, role(actor), null);
        }
        if (!valid(factory) || (target != null && !target.equals(factory))) {
            throw new IOException("Authenticated analysis factory does not match target");
        }
        return new PythonAnalysisIdentity(factory, role(actor), actor.id().toString());
    }

    private static String role(AuthenticatedActor actor) {
        String role = actor.role();
        if (!valid(role) || (!actor.isPlatformAdmin() && PlatformRoleBoundary.isPlatformTier(role))) {
            return SYSTEM_ROLE;
        }
        return role.toLowerCase(Locale.ROOT);
    }

    private static boolean valid(String value) {
        return value != null && HEADER_VALUE.matcher(value).matches();
    }

    public Request.Builder apply(Request.Builder builder, boolean includeUser) {
        if (factoryId != null) {
            builder.header("X-Factory-Id", factoryId);
        }
        builder.header("X-User-Role", role);
        if (includeUser && userId != null) {
            builder.header("X-User-Id", userId);
        }
        return builder;
    }
}
