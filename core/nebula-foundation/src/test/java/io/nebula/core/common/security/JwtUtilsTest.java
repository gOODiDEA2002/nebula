package io.nebula.core.common.security;

import io.nebula.core.common.security.JwtUtils.JwtParseResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.crypto.SecretKey;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.*;

/**
 * JwtUtils单元测试
 */
class JwtUtilsTest {
    
    private SecretKey testKey;
    
    @BeforeEach
    void setUp() {
        testKey = JwtUtils.generateKey();
    }
    
    // ====================
    // 密钥生成测试
    // ====================
    
    @Test
    void testGenerateKey() {
        SecretKey key = JwtUtils.generateKey();
        
        assertThat(key.getAlgorithm()).isEqualTo("HmacSHA256");
        assertThat(key.getEncoded()).isNotEmpty();
    }

    @Test
    void testKeyFromBase64() {
        String base64Key = JwtUtils.keyToBase64(testKey);
        assertThat(base64Key).isNotEmpty().isBase64();
        SecretKey restoredKey = JwtUtils.keyFromBase64(base64Key);
        
        assertThat(restoredKey.getEncoded()).isEqualTo(testKey.getEncoded());
    }
    
    // ====================
    // Token生成测试
    // ====================

    // ====================
    // Token解析测试
    // ====================
    
    @Test
    void testParseToken() {
        String token = JwtUtils.generateToken("user-123", testKey);
        
        assertThat(token.split("\\.")).hasSize(3);
        JwtParseResult result = JwtUtils.parseToken(token, testKey);
        
        assertThat(result.isValid()).isTrue();
        assertThat(result.getSubject()).isEqualTo("user-123");
        assertThat(result.getIssuer()).isEqualTo("nebula");
        assertThat(result.getIssuedAt()).isNotNull();
        assertThat(result.getExpiration()).isNotNull();
    }
    
    @Test
    void testParseTokenWithClaims() {
        Map<String, Object> claims = new HashMap<>();
        claims.put("username", "testuser");
        claims.put("role", "admin");
        claims.put("age", 25);
        
        String token = JwtUtils.generateToken("user-123", claims, testKey);
        JwtParseResult result = JwtUtils.parseToken(token, testKey);
        
        assertThat(result.isValid()).isTrue();
        assertThat(result.getClaim("username", String.class)).isEqualTo("testuser");
        assertThat(result.getClaim("role", String.class)).isEqualTo("admin");
        assertThat(result.getClaim("age", Integer.class)).isEqualTo(25);
    }
    
    @Test
    void testParseTokenInvalidToken() {
        JwtParseResult result = JwtUtils.parseToken("invalid.token.here", testKey);
        
        assertThat(result.isValid()).isFalse();
        assertThat(result.getErrorMessage()).isNotNull();
    }
    
    @Test
    void testParseTokenExpired() {
        Duration expiration = Duration.ofSeconds(-1);
        String token = JwtUtils.generateToken("user-123", null, expiration, testKey);

        JwtParseResult result = JwtUtils.parseToken(token, testKey);
        
        assertThat(result.isValid()).isFalse();
        assertThat(result.isExpired()).isTrue();
        assertThat(result.getErrorMessage()).contains("过期");
        assertThat(result.getRemainingTime()).isNull();
    }
    
    @Test
    void testParseTokenWrongKey() {
        String token = JwtUtils.generateToken("user-123", testKey);
        SecretKey wrongKey = JwtUtils.generateKey();
        
        JwtParseResult result = JwtUtils.parseToken(token, wrongKey);
        
        assertThat(result.isValid()).isFalse();
        assertThat(result.getErrorMessage()).contains("签名验证失败");
    }
    
    // ====================
    // Token验证测试
    // ====================
    
    @Test
    void testIsTokenValid() {
        String token = JwtUtils.generateToken("user-123", testKey);
        
        boolean isValid = JwtUtils.isTokenValid(token, testKey);
        
        assertThat(isValid).isTrue();
    }
    
    @Test
    void testIsTokenValidInvalidToken() {
        boolean isValid = JwtUtils.isTokenValid("invalid.token", testKey);
        
        assertThat(isValid).isFalse();
    }
    
    @Test
    void testGetSubject() {
        String token = JwtUtils.generateToken("user-123", testKey);
        
        String subject = JwtUtils.getSubject(token, testKey);
        
        assertThat(subject).isEqualTo("user-123");
    }
    
    @Test
    void testGetSubjectInvalidToken() {
        String subject = JwtUtils.getSubject("invalid.token", testKey);
        
        assertThat(subject).isNull();
    }
    
    @Test
    void testGetClaim() {
        Map<String, Object> claims = new HashMap<>();
        claims.put("username", "testuser");
        
        String token = JwtUtils.generateToken("user-123", claims, testKey);
        String username = JwtUtils.getClaim(token, testKey, "username", String.class);
        
        assertThat(username).isEqualTo("testuser");
    }
    
    @Test
    void testGetClaimNotExist() {
        String token = JwtUtils.generateToken("user-123", testKey);
        String value = JwtUtils.getClaim(token, testKey, "nonexistent", String.class);
        
        assertThat(value).isNull();
    }
    
    // ====================
    // Token刷新测试
    // ====================
    
    @Test
    void testRefreshToken() {
        Map<String, Object> claims = new HashMap<>();
        claims.put("username", "testuser");
        claims.put("role", "admin");
        
        String originalToken = JwtUtils.generateToken("user-123", claims, Duration.ofHours(1), testKey);

        // 已修复(T-A3-7)：refreshToken 先把不可变 Claims 拷贝到可变 Map，不再抛 UnsupportedOperationException
        String refreshed = JwtUtils.refreshToken(originalToken, testKey, Duration.ofHours(2));

        assertThat(refreshed).isNotNull();
        JwtUtils.JwtParseResult parsed = JwtUtils.parseToken(refreshed, testKey);
        assertThat(parsed.isValid()).isTrue();
        assertThat(parsed.getSubject()).isEqualTo("user-123");
    }
    
    @Test
    void testRefreshTokenInvalidToken() {
        String refreshed = JwtUtils.refreshToken("invalid.token", testKey, Duration.ofHours(1));
        
        assertThat(refreshed).isNull();
    }
    
    // ====================
    // Token过期检查测试
    // ====================
    
    @Test
    void testIsTokenExpiringSoon() {
        Duration expiration = Duration.ofMinutes(5);
        String token = JwtUtils.generateToken("user-123", null, expiration, testKey);
        
        // 检查在10分钟内过期
        boolean expiringSoon = JwtUtils.isTokenExpiringSoon(token, testKey, Duration.ofMinutes(10));
        
        assertThat(expiringSoon).isTrue();
    }
    
    @Test
    void testIsTokenNotExpiringSoon() {
        Duration expiration = Duration.ofHours(24);
        String token = JwtUtils.generateToken("user-123", null, expiration, testKey);
        
        // 检查在10分钟内过期
        boolean expiringSoon = JwtUtils.isTokenExpiringSoon(token, testKey, Duration.ofMinutes(10));
        
        assertThat(expiringSoon).isFalse();
    }
    
    // ====================
    // JwtParseResult测试
    // ====================
    
    @Test
    void testGetRemainingTime() {
        Duration expiration = Duration.ofHours(1);
        String token = JwtUtils.generateToken("user-123", null, expiration, testKey);
        
        JwtParseResult result = JwtUtils.parseToken(token, testKey);
        Duration remaining = result.getRemainingTime();
        
        assertThat(remaining.toMinutes()).isCloseTo(60, within(1L));
    }
}

