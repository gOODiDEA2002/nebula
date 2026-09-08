package io.nebula.ai.agent.schema;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class FrameworkBoundaryTest {
    @Test
    void everyPublicProductionSignatureIsIndependentOfSdkAndBusinessTypes() throws Exception {
        Path root = Path.of(ProtocolCodec.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        int publicTypes = 0;
        try (var files = Files.walk(root.resolve("io/nebula/ai/agent"))) {
            for (Path file : files.filter(path -> path.toString().endsWith(".class")).toList()) {
                String name = root.relativize(file).toString().replace('/', '.').replace('\\', '.').replaceAll("\\.class$", "");
                Class<?> type = Class.forName(name, false, ProtocolCodec.class.getClassLoader());
                if (!Modifier.isPublic(type.getModifiers())) continue;
                publicTypes++;
                for (var method : type.getDeclaredMethods()) {
                    if (Modifier.isPublic(method.getModifiers())) check(method.toGenericString());
                }
                for (var constructor : type.getConstructors()) check(constructor.toGenericString());
                for (var field : type.getDeclaredFields()) {
                    if (Modifier.isPublic(field.getModifiers())) check(field.toGenericString());
                }
            }
        }
        assertThat(publicTypes).isGreaterThan(20);
    }

    private static void check(String signature) {
        assertThat(signature).doesNotContain("tools.jackson", "com.networknt", "org.springframework", "com.vocoor",
                "io.nebula.verification", "redis", "jakarta.servlet");
    }

    @Test
    void schemasAreBundledDeepImmutableResourcesRatherThanMutableTestDefinitions() {
        assertThat(ProtocolCodec.schemas()).hasSize(12);
        for (String name : ProtocolCodec.schemas().keySet()) {
            assertThat(ProtocolCodec.class.getResource("/agent/schema/" + name + "-1.0.json")).isNotNull();
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> ProtocolCodec.schemas().get(name).clear())
                    .isInstanceOf(UnsupportedOperationException.class);
        }
    }
}
