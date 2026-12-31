package io.nebula.storage.minio;

import com.sun.net.httpserver.HttpServer;
import io.minio.ListObjectsArgs;
import io.minio.MinioClient;
import io.minio.Result;
import io.minio.messages.Item;
import io.nebula.storage.core.exception.StorageException;
import io.nebula.storage.core.model.ObjectSummary;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ObjectListingTest {

    @Test
    void directoryEntryWithoutLastModifiedCanBeListed() throws Exception {
        MinioClient client = mock(MinioClient.class);
        @SuppressWarnings("unchecked")
        Result<Item> result = mock(Result.class);
        Item item = mock(Item.class);
        when(client.listObjects(any(ListObjectsArgs.class))).thenReturn(List.of(result));
        when(result.get()).thenReturn(item);
        when(item.objectName()).thenReturn("folder/");
        when(item.isDir()).thenReturn(true);

        var objects = new MinIOStorageService(client).listObjects("bucket", "folder/");

        assertThat(objects).singleElement().satisfies(summary -> {
            assertThat(summary.isDirectory()).isTrue();
            assertThat(summary.getLastModified()).isNull();
        });
        verify(item, never()).lastModified();
        ArgumentCaptor<ListObjectsArgs> args = ArgumentCaptor.forClass(ListObjectsArgs.class);
        verify(client).listObjects(args.capture());
        assertThat(args.getValue().recursive()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    void onlyFetchesPagesNeededToReachLimit(int limit) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        List<String> queries = new CopyOnWriteArrayList<>();
        server.createContext("/", exchange -> {
            String query = exchange.getRequestURI().getQuery();
            queries.add(query);
            boolean first = !query.contains("continuation-token=page2");
            String xml = """
                    <ListBucketResult xmlns="http://s3.amazonaws.com/doc/2006-03-01/">
                    <Name>bucket</Name><Prefix>folder/</Prefix><KeyCount>1</KeyCount><MaxKeys>%d</MaxKeys>
                    <IsTruncated>%s</IsTruncated>%s
                    <Contents><Key>folder/file%d</Key><LastModified>2026-01-05T10:00:00.000Z</LastModified>
                    <ETag>abc</ETag><Size>20</Size><StorageClass>STANDARD</StorageClass></Contents>
                    </ListBucketResult>""".formatted(limit, first,
                    first ? "<NextContinuationToken>page2</NextContinuationToken>" : "", first ? 1 : 2);
            byte[] body = xml.getBytes(StandardCharsets.UTF_8);
            try (exchange) {
                exchange.getResponseHeaders().set("Content-Type", "application/xml");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        OkHttpClient http = new OkHttpClient();
        server.start();
        try {
            MinioClient client = MinioClient.builder().endpoint("http://127.0.0.1:" + server.getAddress().getPort())
                    .region("us-east-1").httpClient(http).build();
            var page = new MinIOStorageService(client).listObjects("bucket", "folder/", limit, "folder/中 +%");
            assertThat(page).extracting(ObjectSummary::getKey)
                    .containsExactlyElementsOf(List.of("folder/file1", "folder/file2").subList(0, limit));
            assertThat(queries).hasSize(limit);
            assertThat(queries.getFirst()).contains("max-keys=" + limit, "prefix=folder/", "start-after=folder/中 +%");
            if (limit == 2) {
                assertThat(queries.getLast()).contains("continuation-token=page2");
            }
        } finally {
            server.stop(0);
            http.dispatcher().executorService().shutdownNow();
            http.connectionPool().evictAll();
        }
    }

    @Test
    void twoArgumentListingStopsAtThousandAndEmptyBucketReturnsEmptyList() {
        MinioClient client = mock(MinioClient.class);
        Item item = mock(Item.class);
        when(item.isDir()).thenReturn(true);
        when(client.listObjects(any(ListObjectsArgs.class)))
                .thenReturn(Collections.nCopies(1001, new Result<>(item)))
                .thenReturn(List.of());
        MinIOStorageService service = new MinIOStorageService(client);

        assertThat(service.listObjects("bucket", null).size()).isEqualTo(1000);
        assertThat(service.listObjects("empty", null)).isEmpty();
    }

    @Test
    void failsOnRequiredPageErrorAndIgnoresPagesBeyondLimit() {
        MinioClient client = mock(MinioClient.class);
        Item item = mock(Item.class);
        when(item.isDir()).thenReturn(true);
        IOException error = new IOException("later page failed");
        when(client.listObjects(any(ListObjectsArgs.class))).thenReturn(List.of(new Result<>(item), new Result<>(error)));
        MinIOStorageService service = new MinIOStorageService(client);

        assertThat(service.listObjects("bucket", "", 1, null)).hasSize(1);
        assertThatThrownBy(() -> service.listObjects("bucket", "", 2, null))
                .isInstanceOf(StorageException.class)
                .hasCause(error);
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 0, 1001})
    void invalidLimitFailsBeforeRequest(int limit) {
        MinioClient client = mock(MinioClient.class);
        assertThatThrownBy(() -> new MinIOStorageService(client).listObjects("bucket", "", limit, null))
                .isInstanceOf(StorageException.class)
                .hasCauseInstanceOf(IllegalArgumentException.class);
        verify(client, never()).listObjects(any(ListObjectsArgs.class));
    }
}
