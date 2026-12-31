package io.nebula.web.interceptor;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** 共享缓存的新鲜度计算。无法确定有效期时不缓存。 */
record ResponseFreshness(int ttlSeconds, long initialAgeMillis) {

    private static final DateTimeFormatter HTTP_DATE =
            DateTimeFormatter.RFC_1123_DATE_TIME.withResolverStyle(ResolverStyle.STRICT);
    private static final Set<String> BYPASS = Set.of("no-cache", "no-store", "private",
            "max-age", "s-maxage", "min-fresh", "max-stale", "must-revalidate", "proxy-revalidate");

    static boolean bypass(HttpServletRequest request) {
        var values = request.getHeaders("Cache-Control");
        if (!values.hasMoreElements()) {
            var pragmas = request.getHeaders("Pragma");
            while (pragmas.hasMoreElements()) {
                for (String directive : directives(pragmas.nextElement())) {
                    if ("no-cache".equals(name(directive))) return true;
                }
            }
            return false;
        }
        while (values.hasMoreElements()) {
            for (String directive : directives(values.nextElement())) {
                if (BYPASS.contains(name(directive))) {
                    return true;
                }
            }
        }
        return false;
    }

    static ResponseFreshness calculate(HttpServletResponse response, int defaultTtl, long start, long now) {
        if (defaultTtl <= 0 || now < start || response.getHeaders("Date").size() > 1) {
            return null;
        }
        try {
            Long maxAge = null;
            Long sharedMaxAge = null;
            for (String header : response.getHeaders("Cache-Control")) {
                for (String directive : directives(header)) {
                    switch (name(directive)) {
                        case "private", "no-cache", "no-store" -> { return null; }
                        case "max-age" -> {
                            if (maxAge != null) return null;
                            maxAge = secondsMillis(argument(directive));
                        }
                        case "s-maxage" -> {
                            if (sharedMaxAge != null) return null;
                            sharedMaxAge = secondsMillis(argument(directive));
                        }
                    }
                }
            }

            // RFC 9111 §4.2.3。已有年龄加处理耗时，与 Date 表示的年龄取大值。
            String ageHeader = response.getHeader("Age");
            long age = ageHeader == null ? 0 : secondsMillis(ageHeader);
            String dateHeader = response.getHeader("Date");
            long date = dateHeader == null ? now : parseDate(dateHeader);
            long initialAge = Math.max(Math.subtractExact(now, date), Math.addExact(age, now - start));
            Long lifetime = sharedMaxAge != null ? sharedMaxAge : maxAge;
            if (lifetime == null && response.containsHeader("Expires")) {
                lifetime = Math.subtractExact(parseDate(response.getHeader("Expires")), date);
            }

            int ttl = defaultTtl;
            if (lifetime != null) {
                if (lifetime <= initialAge) return null;
                ttl = (int) Math.min(defaultTtl, (lifetime - initialAge) / 1000);
            }
            if (ttl == 0 || initialAge > Long.MAX_VALUE - ttl * 1000L) return null;
            return new ResponseFreshness(ttl, initialAge);
        } catch (NumberFormatException | ArithmeticException | DateTimeParseException invalid) {
            return null;
        }
    }

    private static long parseDate(String header) {
        return ZonedDateTime.parse(header, HTTP_DATE).toInstant().toEpochMilli();
    }

    private static long secondsMillis(String header) {
        String value = header.trim();
        if (value.isEmpty() || !value.chars().allMatch(c -> c >= '0' && c <= '9')) {
            throw new NumberFormatException();
        }
        return Math.multiplyExact(Long.parseLong(value), 1000);
    }

    private static String name(String directive) {
        int equals = directive.indexOf('=');
        return (equals < 0 ? directive : directive.substring(0, equals)).trim().toLowerCase(Locale.ROOT);
    }

    private static String argument(String directive) {
        String value = directive.substring(directive.indexOf('=') + 1).trim();
        return value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")
                ? value.substring(1, value.length() - 1) : value;
    }

    // 扩展指令的引号内允许出现逗号。引号不完整时按不可复用处理。
    private static List<String> directives(String header) {
        var result = new ArrayList<String>();
        boolean quoted = false;
        int start = 0;
        for (int i = 0; i < header.length(); i++) {
            char c = header.charAt(i);
            if (quoted && c == '\\') {
                i++;
            } else if (c == '"') {
                quoted = !quoted;
            } else if (!quoted && c == ',') {
                result.add(header.substring(start, i));
                start = i + 1;
            }
        }
        if (quoted) return List.of("no-cache");
        result.add(header.substring(start));
        return result;
    }
}
