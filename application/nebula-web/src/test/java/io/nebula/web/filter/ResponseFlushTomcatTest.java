package io.nebula.web.filter;

import io.nebula.web.autoconfigure.WebProperties;
import jakarta.servlet.Filter;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.catalina.Context;
import org.apache.catalina.startup.Tomcat;
import org.apache.tomcat.util.descriptor.web.FilterDef;
import org.apache.tomcat.util.descriptor.web.FilterMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URI;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

class ResponseFlushTomcatTest {

    @Test
    void clientReceivesFirstChunkWhileServletIsStillWaiting(@TempDir Path dir) throws Exception {
        var tomcat = new Tomcat();
        tomcat.setBaseDir(dir.toString());
        tomcat.setPort(0);
        tomcat.getConnector().setProperty("address", "127.0.0.1");
        Context context = tomcat.addContext("", dir.toString());
        var log = new WebProperties.RequestLogging();
        log.setEnabled(true);
        log.setIncludeResponseBody(true);
        var cache = new WebProperties.Cache();
        cache.setEnabled(true);
        addFilter(context, new RequestLoggingFilter(log));
        addFilter(context, new ResponseCacheFilter(cache));

        var clientReceived = new CountDownLatch(1);
        Tomcat.addServlet(context, "two-parts", new HttpServlet() {
            @Override
            protected void doGet(HttpServletRequest request, HttpServletResponse response) throws IOException {
                response.setContentType("text/plain;charset=UTF-8");
                response.setHeader("X-Test", "ok");
                var output = response.getWriter();
                output.write("first");
                response.flushBuffer();
                try {
                    if (clientReceived.await(10, TimeUnit.SECONDS)) {
                        output.write("second");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        });
        context.addServletMappingDecoded("/parts", "two-parts");

        try {
            tomcat.start();
            var uri = URI.create("http://127.0.0.1:" + tomcat.getConnector().getLocalPort() + "/parts");
            var connection = (HttpURLConnection) uri.toURL().openConnection(Proxy.NO_PROXY);
            connection.setConnectTimeout(3000);
            connection.setReadTimeout(5000);
            try (var input = connection.getInputStream()) {
                assertThat(connection.getHeaderField("X-Test")).isEqualTo("ok");
                assertThat(input.readNBytes(5)).isEqualTo("first".getBytes(UTF_8));
                clientReceived.countDown();
                assertThat(input.readAllBytes()).isEqualTo("second".getBytes(UTF_8));
            } finally {
                clientReceived.countDown();
                connection.disconnect();
            }
        } finally {
            clientReceived.countDown();
            try {
                tomcat.stop();
            } finally {
                tomcat.destroy();
            }
        }
    }

    private static void addFilter(Context context, Filter filter) {
        var definition = new FilterDef();
        definition.setFilter(filter);
        definition.setFilterName(filter.getClass().getSimpleName());
        context.addFilterDef(definition);
        var mapping = new FilterMap();
        mapping.setFilterName(definition.getFilterName());
        mapping.addURLPattern("/*");
        context.addFilterMap(mapping);
    }
}
