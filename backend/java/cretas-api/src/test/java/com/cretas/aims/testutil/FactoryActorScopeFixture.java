package com.cretas.aims.testutil;

import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.BeforeEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;

/** Supplies the verified identity normally captured by the production request entry. */
public final class FactoryActorScopeFixture implements BeforeEachCallback, AfterEachCallback {
    private final AuthenticatedActor actor;

    public FactoryActorScopeFixture(long id, String factory, String role) {
        actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, id, factory, role);
    }

    @Override
    public void beforeEach(ExtensionContext context) {
        context.getStore(ExtensionContext.Namespace.create(FactoryActorScopeFixture.class))
                .put(this, AuthenticatedActor.trustedAsyncScope(actor));
    }

    @Override
    public void afterEach(ExtensionContext context) {
        var scope = context.getStore(ExtensionContext.Namespace.create(FactoryActorScopeFixture.class))
                .remove(this, AuthenticatedActor.ActorScope.class);
        if (scope != null) scope.close();
    }
}
