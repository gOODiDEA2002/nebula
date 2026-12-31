package io.nebula.autoconfigure.crawler;

import com.sun.net.httpserver.HttpServer;
import io.nebula.crawler.core.CrawlerRequest;
import io.nebula.crawler.http.HttpCrawlerEngine;
import io.nebula.crawler.http.config.HttpCrawlerProperties;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.zip.GZIPOutputStream;

import static org.assertj.core.api.Assertions.assertThat;

class CrawlerClasspathTest {

    @Test
    void decodesGzipAlongsideStorageAndMessagingDependencies() throws Exception {
        var bytes = new ByteArrayOutputStream();
        try (var gzip = new GZIPOutputStream(bytes)) {
            gzip.write("完整正文".getBytes(StandardCharsets.UTF_8));
        }
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                exchange.getResponseHeaders().set("Content-Encoding", "gzip");
                exchange.sendResponseHeaders(200, bytes.size());
                bytes.writeTo(exchange.getResponseBody());
            }
        });
        var engine = new HttpCrawlerEngine(new HttpCrawlerProperties(), null);
        try {
            server.start();
            var request = CrawlerRequest.builder().url("http://127.0.0.1:" + server.getAddress().getPort())
                    .retryCount(0).build();
            assertThat(engine.crawl(request).getContent()).isEqualTo("完整正文");
        } finally {
            server.stop(0);
            engine.shutdown();
        }
    }
}
