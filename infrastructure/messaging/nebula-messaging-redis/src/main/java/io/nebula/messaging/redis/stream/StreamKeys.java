package io.nebula.messaging.redis.stream;

/** 辅助键与原始流始终在同一个 Redis Cluster 哈希槽内。 */
record StreamKeys(String stream) {
    StreamKeys {
        int open = stream.indexOf('{');
        if (stream.indexOf('}') >= 0 && (open < 0 || stream.indexOf('}', open + 1) <= open + 1)) {
            throw new IllegalArgumentException("无法为该 Stream 构造同槽辅助键: " + stream);
        }
    }

    String delayed() {
        return auxiliary("delayed");
    }

    String boundary(String group) {
        return auxiliary("boundary:" + group);
    }

    String failures(String group) {
        return auxiliary("failed:" + group);
    }

    private String auxiliary(String suffix) {
        int open = stream.indexOf('{');
        int close = open < 0 ? -1 : stream.indexOf('}', open + 1);
        if (close > open + 1) {
            // 原键有有效的哈希标签。保留整个键，区分同一租户下的不同流。
            return "nebula:mq:" + stream.length() + ":" + stream + ":" + suffix;
        }
        return "nebula:mq:{" + stream + "}:" + suffix;
    }
}
