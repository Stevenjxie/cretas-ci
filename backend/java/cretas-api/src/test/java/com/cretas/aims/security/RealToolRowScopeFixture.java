package com.cretas.aims.security;

import com.cretas.aims.ai.tool.ToolRbacGuard;
import com.cretas.aims.entity.User;
import com.cretas.aims.repository.RoleDefinitionRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.service.impl.PermissionServiceImpl;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Optional;
import java.util.UUID;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Real subject and row-scope policies backed by synthetic account data and an in-memory SQL database. */
public final class RealToolRowScopeFixture implements AutoCloseable {
    private final EmbeddedDatabase database = new EmbeddedDatabaseBuilder().setType(EmbeddedDatabaseType.H2)
            .setName("scope_" + UUID.randomUUID() + ";MODE=PostgreSQL").build();
    public final JdbcTemplate jdbc = new JdbcTemplate(database);
    public final UserRepository users = mock(UserRepository.class);
    public final PermissionServiceImpl permissions = new PermissionServiceImpl();
    public final BusinessRowScope scope = new BusinessRowScope(
            new DataScopeResolver(users, mock(RoleDefinitionRepository.class), jdbc), jdbc);
    public final ToolRbacGuard guard = new ToolRbacGuard();

    public RealToolRowScopeFixture() {
        jdbc.execute("CREATE TABLE factory_role_data_scopes (factory_id varchar NOT NULL, role_code varchar NOT NULL, "
                + "data_scope varchar NOT NULL, PRIMARY KEY (factory_id, role_code))");
        // Empty L2/L1 permission layers: the real three-layer resolver falls through to the hard-coded matrix.
        ReflectionTestUtils.setField(permissions, "platformRepo",
                mock(com.cretas.aims.repository.permission.PlatformRolePermissionRepository.class));
        ReflectionTestUtils.setField(permissions, "factoryConfigRepo",
                mock(com.cretas.aims.repository.config.FactoryModuleConfigRepository.class));
        ReflectionTestUtils.setField(guard, "userRepository", users);
        ReflectionTestUtils.setField(guard, "permissionService", permissions);
    }

    public AuthenticatedActor factoryActor(String factory, long id, String role, String configuredScope) {
        User user = new User();
        user.setId(id);
        user.setFactoryId(factory);
        user.setRoleCode(role);
        user.setIsActive(true);
        when(users.findById(id)).thenReturn(Optional.of(user));
        when(users.findByIdAndFactoryId(id, factory)).thenReturn(Optional.of(user));
        if (configuredScope != null) {
            jdbc.update("MERGE INTO factory_role_data_scopes KEY (factory_id, role_code) VALUES (?, ?, ?)",
                    factory, role, configuredScope);
        }
        return new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, id, factory, role);
    }

    @Override
    public void close() {
        database.shutdown();
    }
}
