package io.nebula.ai.rag.index;

import io.nebula.ai.rag.chunking.DocumentChunk;
import io.nebula.ai.rag.chunking.pack.LengthMeasure;
import io.nebula.ai.rag.chunking.pack.PackOptions;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.TreeMap;
import java.util.UUID;

/** 已完成文档用配置判断是否重算。未声明版本的长度度量还要核对本轮实际分块。 */
record PackSignature(String settings, boolean compareOutput) {

    static PackSignature of(PackOptions options) {
        var key = new Fields();
        key.add(options.getMaxChunkSize());
        key.add(options.getOverlap());
        key.add(options.isBreadcrumbToContent());
        key.add(options.isCodeSummaryToContent());
        key.add(options.getPreserveTypes().stream().map(Enum::name).sorted().toList());
        var separators = options.getSeparators();
        key.add(separators.levelCount());
        for (int level = 0; level < separators.levelCount(); level++) {
            key.add(separators.separatorsAt(level));
        }
        boolean chars = options.getLengthMeasure() == LengthMeasure.chars();
        String version = options.getLengthMeasureVersion();
        boolean compare = !chars && (version == null || version.isBlank());
        key.add(chars ? "chars" : "custom");
        if (!chars && !compare) key.add(version);
        return new PackSignature("pack-v1:" + key.hash(), compare);
    }

    record Version(String signature, String target) {}

    // 断点比较还要包含文档、块内容及写入元数据，排除每轮变化的 createdAt。
    Version version(SourceDocument doc, List<DocumentChunk> chunks) {
        var key = new Fields();
        key.add(settings);
        key.add(doc.getContentHash());
        key.add(doc.getFormat());
        key.add(chunks.size());
        for (var chunk : chunks) {
            key.add(chunk.getId());
            key.add(chunk.getModuleName());
            key.add(chunk.getChunkType().name());
            key.add(chunk.getTitle());
            key.add(Sha256ContentHash.of(chunk.getContent()));
            var metadata = new TreeMap<>(chunk.getMetadata());
            key.add(metadata.size());
            metadata.forEach((name, value) -> {
                key.add(name);
                key.add(value);
            });
        }
        String target = key.hash();
        return new Version(compareOutput ? "output-v1:" + target : settings, target);
    }

    /** 按类型和长度编码，避免分隔符或列表边界相互混淆。 */
    private static final class Fields {
        private final StringBuilder data = new StringBuilder();

        void add(Object value) {
            switch (value) {
                case null -> data.append('N');
                case String s -> data.append('S').append(s.length()).append(':').append(s);
                case Integer n -> data.append('I').append(n).append(':');
                case Boolean b -> data.append(b ? 'T' : 'F');
                case List<?> items -> {
                    data.append('L').append(items.size()).append(':');
                    items.forEach(this::add);
                }
                default -> {
                    LoggerFactory.getLogger(PackSignature.class).warn(
                            "分块元数据类型 {} 无稳定表示，本轮重新写入", value.getClass().getName());
                    add(UUID.randomUUID().toString());
                }
            }
        }

        String hash() {
            return Sha256ContentHash.of(data.toString());
        }
    }
}
