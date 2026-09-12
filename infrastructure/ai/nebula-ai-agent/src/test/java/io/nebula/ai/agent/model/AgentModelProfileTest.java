package io.nebula.ai.agent.model;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.nio.file.Files;
import java.net.URLClassLoader;
import javax.tools.ToolProvider;
import java.time.Duration;
import static org.assertj.core.api.Assertions.*;

class AgentModelProfileTest {
    @TempDir Path temporary;
    @Test void legacyConstructorKeepsFullHistory() throws Exception {
        var profile = new AgentModelProfile("legacy", "model", 100, 1000, Duration.ofSeconds(1));
        assertThat(AgentModelProfile.class.getMethod("historyRetainedRounds").invoke(profile)).isEqualTo(0);
    }

    @Test void explicitHistoryWindowAcceptsAnyNonnegativeValueAndRejectsNegative() throws Exception {
        var constructor = AgentModelProfile.class.getConstructor(String.class, String.class, int.class,
                long.class, Duration.class, int.class);
        for (int rounds : new int[] {0, 2, Integer.MAX_VALUE}) {
            var profile = constructor.newInstance("explicit", "model", 100, 1000L, Duration.ofSeconds(1), rounds);
            assertThat(AgentModelProfile.class.getMethod("historyRetainedRounds").invoke(profile)).isEqualTo(rounds);
        }
        assertThatThrownBy(() -> constructor.newInstance("explicit", "model", 100, 1000L, Duration.ofSeconds(1), -1))
                .hasCauseInstanceOf(IllegalArgumentException.class);
    }

    @Test void oldCompiledConsumerLinksToThePreservedFiveArgumentConstructor() throws Exception {
        // 只为测试编译旧 API 描述；消费者字节码加载时排除该旧类，由当前真实实现满足链接。
        Path oldApi = temporary.resolve("old/io/nebula/ai/agent/model/AgentModelProfile.java");
        Files.createDirectories(oldApi.getParent());
        Files.writeString(oldApi, """
                package io.nebula.ai.agent.model;
                public record AgentModelProfile(String profileId, String model, int maxOutputTokens,
                    long contextTokenLimit, java.time.Duration timeout) { }
                """);
        Path consumer = temporary.resolve("consumer/LegacyConsumer.java");
        Files.createDirectories(consumer.getParent());
        Files.writeString(consumer, """
                import io.nebula.ai.agent.model.AgentModelProfile;
                public class LegacyConsumer {
                    public static AgentModelProfile create() {
                        return new AgentModelProfile("legacy", "model", 100, 1000, java.time.Duration.ofSeconds(1));
                    }
                }
                """);
        var compiler = ToolProvider.getSystemJavaCompiler();
        assertThat(compiler.run(null, null, null, "-d", temporary.resolve("old").toString(), oldApi.toString())).isZero();
        assertThat(compiler.run(null, null, null, "-classpath", temporary.resolve("old").toString(), "-d",
                consumer.getParent().toString(), consumer.toString())).isZero();
        try (var loader = new URLClassLoader(new java.net.URL[] {consumer.getParent().toUri().toURL()}, AgentModelProfile.class.getClassLoader())) {
            var profile = (AgentModelProfile) loader.loadClass("LegacyConsumer").getMethod("create").invoke(null);
            assertThat(profile.historyRetainedRounds()).isZero();
            assertThat(profile.profileId()).isEqualTo("legacy");
        }
    }
}
