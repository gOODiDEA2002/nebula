package io.nebula.ai.rag.index;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** 在隔离分区验证自定义仓库不会丢弃断点字段。每条管线首次写入前验证一次。 */
final class IndexStateFormat {
    private final IndexStateRepository repository;
    private final String chunkIdFormat;
    private boolean verified;
    private boolean generationVerified;

    IndexStateFormat(IndexStateRepository repository, IndexTargetPolicy policy) {
        this.chunkIdFormat = policy.chunkIdFormat();
        this.repository = repository;
    }

    synchronized void verifyGeneration() {
        if (generationVerified || repository.getClass() == InMemoryIndexStateRepository.class) return;
        verify();

        String key = "nebula-check-" + UUID.randomUUID();
        DocIndexState probe = new DocIndexState(key);
        probe.setChunkIdFormat(chunkIdFormat);
        probe.setSchemaVersion(4);
        probe.setContentHash("4");
        probe.setGeneration(3);
        probe.setBinding(new IndexGenerationBinding(true, Map.of("sink",
                new IndexGenerationBinding.Destination("alias", "g3", "g4")), Map.of("sink", "g4")));
        var pending = new IndexGenerationHistory.Entry(Map.of("sink",
                new IndexGenerationHistory.Target("alias", "g2")), Set.of("sink"),
                IndexGenerationHistory.Phase.PARTITION_PENDING);
        var active = new IndexGenerationHistory.Entry(Map.of("sink",
                new IndexGenerationHistory.Target("alias", "g3")), Set.of(), IndexGenerationHistory.Phase.RETAINED);
        probe.setGenerationHistory(new IndexGenerationHistory(1, Map.of(2L, pending, 3L, active)));
        try {
            repository.save(key, probe.copy());
            var read = repository.load(key).get(key);
            if (read == null || read.getSchemaVersion() != 4 || read.getGeneration() != 3
                    || !probe.getGenerationHistory().equals(read.getGenerationHistory())
                    || !probe.getChunkIdFormat().equals(read.getChunkIdFormat())
                    || !probe.getContentHash().equals(read.getContentHash())
                    || !probe.getBinding().equals(read.getBinding())) {
                throw new IllegalStateException("IndexStateRepository 未完整保存第 4 版代际记录，已停止重建");
            }
        } finally {
            repository.remove(key, key);
        }
        generationVerified = true;
    }

    synchronized void verify() {
        if (verified || repository.getClass() == InMemoryIndexStateRepository.class) {
            return;
        }
        String key = "nebula-check-" + UUID.randomUUID();
        DocIndexState probe = new DocIndexState(key);
        probe.setChunkIdFormat(chunkIdFormat);
        probe.setSchemaVersion(2);
        probe.setContentHash("hash");
        probe.setIndexedFormat("markdown");
        probe.setIndexedPackSignature("pack-v1:" + "a".repeat(64));
        probe.setGeneration(1);
        probe.setChunkIds(List.of("0"));
        probe.setSinkStatus(Map.of("sink", SinkStatus.PENDING));
        probe.setBinding(new IndexGenerationBinding(true, Map.of("sink",
                new IndexGenerationBinding.Destination("alias", "g1", "g2"))));
        probe.setProgress(new IndexProgress("v", Map.of("sink",
                new IndexProgress.Blocks(List.of("0"), List.of("0", "1")))));
        try {
            repository.save(key, probe.copy());
            DocIndexState read = repository.load(key).get(key);
            if (read != null && !probe.getIndexedFormat().equals(read.getIndexedFormat())) {
                throw new IllegalStateException("IndexStateRepository 未保存文档格式 indexedFormat，已停止写入");
            }
            if (read != null && !probe.getIndexedPackSignature().equals(read.getIndexedPackSignature())) {
                throw new IllegalStateException("IndexStateRepository 未保存分块配置 indexedPackSignature，已停止写入");
            }
            if (read == null || read.getSchemaVersion() != 2 || read.getGeneration() != 1
                    || !probe.getChunkIdFormat().equals(read.getChunkIdFormat())
                    || !probe.getContentHash().equals(read.getContentHash())
                    || !probe.getChunkIds().equals(read.getChunkIds())
                    || !probe.getSinkStatus().equals(read.getSinkStatus())
                    || !probe.getBinding().equals(read.getBinding())
                    || !probe.getProgress().equals(read.getProgress())) {
                throw new IllegalStateException("IndexStateRepository 未完整保存第 2 版索引状态，已停止写入");
            }
        } finally {
            repository.remove(key, key);
        }
        verified = true;
    }
}
