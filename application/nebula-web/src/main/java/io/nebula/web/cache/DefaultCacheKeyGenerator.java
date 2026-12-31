package io.nebula.web.cache;

import jakarta.servlet.http.HttpServletRequest;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Collections;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/** 按名称排序，保留同名参数和请求头的值顺序。 */
public class DefaultCacheKeyGenerator implements CacheKeyGenerator {

    private final String keyPrefix;
    private final String[] includeHeaders;

    public DefaultCacheKeyGenerator(String keyPrefix) {
        this(keyPrefix, new String[]{"Accept", "Accept-Language", "Accept-Encoding"});
    }

    public DefaultCacheKeyGenerator(String keyPrefix, String[] includeHeaders) {
        this.keyPrefix = (keyPrefix != null ? keyPrefix : "cache:") + "v3:";
        this.includeHeaders = includeHeaders == null ? new String[0] : Arrays.stream(includeHeaders)
                .map(name -> name.toLowerCase(Locale.ROOT)).distinct().sorted().toArray(String[]::new);
    }

    @Override
    public boolean includesHeader(String lowerCaseName) {
        return Arrays.binarySearch(includeHeaders, lowerCaseName) >= 0;
    }

    @Override
    public String generateKey(HttpServletRequest request) {
        // 只使用容器与受信代理过滤器已经解析的来源，不直接读取转发头。
        String scheme = request.getScheme();
        String host = request.getServerName();
        int port = request.getServerPort();
        if (scheme == null || scheme.isBlank() || host == null || host.isBlank() || port < 1 || port > 65535) {
            return null;
        }
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(bytes)) {
            writeField(out, scheme.toLowerCase(Locale.ROOT));
            writeField(out, host.toLowerCase(Locale.ROOT));
            out.writeInt(port);
            writeField(out, request.getMethod());
            writeField(out, request.getRequestURI());
            Map<String, String[]> params = new TreeMap<>(request.getParameterMap());
            out.writeInt(params.size());
            for (var entry : params.entrySet()) {
                writeField(out, entry.getKey());
                out.writeInt(entry.getValue().length);
                for (String value : entry.getValue()) {
                    writeField(out, value);
                }
            }
            out.writeInt(includeHeaders.length);
            for (String header : includeHeaders) {
                writeField(out, header);
                var values = Collections.list(request.getHeaders(header));
                out.writeInt(values.size());
                for (String value : values) {
                    writeField(out, value);
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        try {
            return keyPrefix + HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(bytes.toByteArray()));
        } catch (NoSuchAlgorithmException e) {
            return keyPrefix + Math.abs(Arrays.hashCode(bytes.toByteArray()));
        }
    }

    private static void writeField(DataOutputStream out, String value) throws IOException {
        if (value == null) {
            out.writeInt(-1);
            return;
        }
        byte[] data = value.getBytes(StandardCharsets.UTF_8);
        out.writeInt(data.length);
        out.write(data);
    }
}
