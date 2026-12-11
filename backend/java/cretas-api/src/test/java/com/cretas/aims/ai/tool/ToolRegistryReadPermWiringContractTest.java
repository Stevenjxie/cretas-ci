package com.cretas.aims.ai.tool;

import com.cretas.aims.CretasBackendApplication;
import com.cretas.aims.ai.tool.gateway.ToolInvocationEntry;
import com.cretas.aims.ai.tool.gateway.readperm.ReadPermModeResolver;
import com.cretas.aims.ai.tool.gateway.readperm.ToolReadPermissionGate;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;

class ToolRegistryReadPermWiringContractTest {
    @Test
    void fullApplicationInjectsItsReadPermissionModeResolverIntoToolRegistry() {
        SpringApplication application = new SpringApplication(CretasBackendApplication.class);
        var previousHook = ToolInvocationEntry.readPermissionHook();
        try {
            ToolInvocationEntry.ReadPermissionHook contextGate;
            try (var context = application.run(
                    "--spring.profiles.active=test",
                    "--spring.main.web-application-type=none",
                    "--spring.datasource.url=jdbc:h2:mem:tool_registry_read_perm_wiring;MODE=PostgreSQL;"
                            + "DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;NON_KEYWORDS=MONTH,YEAR,VALUE",
                    "--" + ReadPermModeResolver.PROPERTY + "=enforce")) {
                ToolRegistry registry = context.getBean(ToolRegistry.class);
                ReadPermModeResolver resolver = context.getBean(ReadPermModeResolver.class);
                assertThat(resolver.mode(null)).isEqualTo(ReadPermModeResolver.Mode.ENFORCE);
                assertThat(ReflectionTestUtils.getField(registry, "readPermModes"))
                        .as("the application resolver injected into ToolRegistry")
                        .isSameAs(resolver);
                contextGate = context.getBean(ToolReadPermissionGate.class);
                assertThat(ToolInvocationEntry.readPermissionHook())
                        .as("the running context installed its gate").isSameAs(contextGate);
            }
            // B668: closing the context must take its gate off the JVM-wide hook (@PreDestroy); otherwise
            // later tests in the same JVM run behind an ENFORCE gate bound to a closed context.
            assertThat(ToolInvocationEntry.readPermissionHook())
                    .as("closed context left its read-permission gate installed").isNotSameAs(contextGate);
        } finally {
            // Restore whatever was installed before (e.g. a cached Spring context's gate).
            ToolInvocationEntry.installReadPermissionHook(previousHook);
        }
    }
}
