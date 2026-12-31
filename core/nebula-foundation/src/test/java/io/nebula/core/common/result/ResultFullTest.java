package io.nebula.core.common.result;

import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.*;

/**
 * 请求 ID 与时间戳
 */
class ResultFullTest {
    
    @Test
    void testWithRequestId() {
        String requestId = "req-123456";
        
        Result<String> result = Result.success("data").withRequestId(requestId);
        
        assertThat(result.getRequestId()).isEqualTo(requestId);
    }
    
    @Test
    void testWithRequestIdChaining() {
        String requestId = "req-123456";
        
        Result<String> result = Result.<String>error("ERROR", "错误")
                .withRequestId(requestId);
        
        assertThat(result.getRequestId()).isEqualTo(requestId);
        assertThat(result.isSuccess()).isFalse();
    }
    
    @Test
    void testTimestampAutoSet() {
        LocalDateTime before = LocalDateTime.now();
        Result<Void> result = Result.success();
        LocalDateTime after = LocalDateTime.now();
        
        assertThat(result.getTimestamp()).isBetween(before, after);
    }
}
