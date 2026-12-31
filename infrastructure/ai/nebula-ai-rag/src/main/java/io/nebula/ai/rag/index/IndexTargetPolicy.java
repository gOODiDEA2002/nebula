package io.nebula.ai.rag.index;

import io.nebula.ai.rag.chunking.DocumentChunk;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 同一组物理目标的写入约定。接管已有目标前须核实来源、格式和状态分区，
 * 空分区不能证明物理目标为空。旧格式和单源建代均要求该来源独占所有目标。
 */
public record IndexTargetPolicy(String exclusiveSource, String chunkIdFormat) {
    private static final Pattern V2_ID = Pattern.compile("v2-[a-f0-9]{64}-[0-9]+");
    public static final String LEGACY = "legacy";
    public static final String SOURCE_V2 = "source-v2";

    public IndexTargetPolicy {
        if (exclusiveSource != null && exclusiveSource.isBlank()) {
            throw new IllegalArgumentException("独占来源名不能为空");
        }
        if (!SOURCE_V2.equals(chunkIdFormat) && !LEGACY.equals(chunkIdFormat)) {
            throw new IllegalArgumentException("未知块 ID 格式 " + chunkIdFormat);
        }
        if (LEGACY.equals(chunkIdFormat) && exclusiveSource == null) {
            throw new IllegalArgumentException("旧格式必须配置独占来源");
        }
    }

    public static IndexTargetPolicy shared() {
        return new IndexTargetPolicy(null, SOURCE_V2);
    }

    static IndexTargetPolicy legacy(String source) {
        return new IndexTargetPolicy(source, LEGACY);
    }

    void requireSource(String source, boolean rebuilding) {
        if (rebuilding && exclusiveSource == null) {
            throw new IllegalStateException("共享索引禁止单源建代、切换和清理，请先核实独占来源");
        }
        if (exclusiveSource != null && !exclusiveSource.equals(source)) {
            throw new IllegalStateException("索引独占来源 " + exclusiveSource + " 与请求来源 " + source + " 不匹配");
        }
    }

    void requireFormat(String source, String stored) {
        if (!chunkIdFormat.equals(stored == null ? LEGACY : stored)) {
            throw new IllegalStateException("来源 " + source + " 的 chunkIdFormat 与目标不符，已停止写删，请核对独占归属或另建索引");
        }
    }

    void verifyPartition(String source, Map<String, DocIndexState> states) {
        states.forEach((id, state) -> {
            requireFormat(source, state.getChunkIdFormat());
            if (!id.equals(state.getDocId())) {
                throw new IllegalStateException("来源 " + source + " 的文档状态与 ID 不符 " + id);
            }
            // 仅验证归属，不根据序号重建待删清单。
            String prefix = SOURCE_V2.equals(chunkIdFormat) ? prefix(source, id) : null;
            checkIds(state.getChunkIds(), prefix);
            if (state.getProgress() != null) {
                state.getProgress().backends().values().forEach(blocks -> checkIds(blocks.possible(), prefix));
            }
        });
    }

    private static void checkIds(List<String> ids, String prefix) {
        if (ids == null) return;
        for (String id : ids) {
            boolean valid = prefix == null ? !V2_ID.matcher(id).matches()
                    : id.startsWith(prefix) && V2_ID.matcher(id).matches();
            if (!valid) {
                throw new IllegalStateException("块 " + id + " 与来源或块 ID 格式不符");
            }
        }
    }

    void assign(String source, String docId, List<DocumentChunk> chunks) {
        String prefix = SOURCE_V2.equals(chunkIdFormat) ? prefix(source, docId) : null;
        for (int i = 0; i < chunks.size(); i++) {
            var chunk = chunks.get(i);
            if (prefix != null) chunk.setId(prefix + i);
            chunk.addMetadata("sourceName", source);
        }
    }

    private static String prefix(String source, String docId) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            append(digest, source);
            append(digest, docId);
            return "v2-" + HexFormat.of().formatHex(digest.digest()) + "-";
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void append(MessageDigest digest, String field) {
        if (!StandardCharsets.UTF_8.newEncoder().canEncode(field)) {
            throw new IllegalArgumentException("来源或文档 ID 含无效字符");
        }
        byte[] bytes = field.getBytes(StandardCharsets.UTF_8);
        digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array());
        digest.update(bytes);
    }
}
