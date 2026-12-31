package io.nebula.storage.minio;

import io.minio.GetObjectArgs;
import io.minio.GetObjectResponse;
import io.minio.MinioClient;
import io.minio.StatObjectArgs;
import io.minio.errors.ErrorResponseException;
import io.minio.messages.ErrorResponse;
import io.nebula.storage.core.exception.StorageException;
import io.nebula.storage.core.model.StorageResult;
import okhttp3.Headers;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 文件下载功能测试
 */
@ExtendWith(MockitoExtension.class)
class FileDownloadTest {
    
    @Mock
    private MinioClient minioClient;
    
    private MinIOStorageService storageService;
    
    @BeforeEach
    void setUp() {
        storageService = new MinIOStorageService(minioClient);
    }
    
    @Test
    void testDownload() throws Exception {
        String bucket = "test-bucket";
        String key = "test-file.txt";
        byte[] content = "first".getBytes(StandardCharsets.UTF_8);
        Headers headers = Headers.of(
                "Content-Type", "text/plain", "Content-Length", "5",
                "ETag", "\"one\"", "Last-Modified", "Wed, 21 Oct 2015 07:28:00 GMT",
                "X-Amz-Meta-Author", "test-user", "x-amz-meta-x-amz-meta-key", "value");
        InputStream stream = spy(new ByteArrayInputStream(content));
        GetObjectResponse response = new GetObjectResponse(headers, bucket, "us-east-1", key, stream);
        when(minioClient.getObject(any(GetObjectArgs.class))).thenReturn(response);

        StorageResult result = storageService.download(bucket, key);

        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getBucket()).isEqualTo(bucket);
        assertThat(result.getKey()).isEqualTo(key);
        assertThat(result.getMetadata().getContentLength()).isEqualTo(5L);
        assertThat(result.getMetadata().getContentType()).isEqualTo("text/plain");
        assertThat(result.getMetadata().getEtag()).isEqualTo("one");
        assertThat(result.getMetadata().getLastModified()).isEqualTo(
                LocalDateTime.ofInstant(Instant.parse("2015-10-21T07:28:00Z"), ZoneId.systemDefault()));
        assertThat(result.getMetadata().getUserMetadata())
                .containsEntry("author", "test-user")
                .containsEntry("x-amz-meta-key", "value")
                .hasSize(2);
        verify(minioClient).getObject(argThat(args -> args.bucket().equals(bucket) && args.object().equals(key)));
        verify(minioClient, never()).statObject(any(StatObjectArgs.class));
        verify(stream, never()).close();
        try (InputStream downloaded = result.getInputStream()) {
            assertThat(downloaded.read()).isEqualTo((int) 'f');
        }
        verify(stream).close();
    }

    @Test
    void absentLengthIsDifferentFromEmptyFile() throws Exception {
        when(minioClient.getObject(any(GetObjectArgs.class))).thenReturn(
                new GetObjectResponse(Headers.of(), "bucket", "us-east-1", "unknown", InputStream.nullInputStream()),
                new GetObjectResponse(Headers.of("Content-Length", "0"), "bucket", "us-east-1", "empty",
                        InputStream.nullInputStream()));

        StorageResult unknown = storageService.download("bucket", "unknown");
        try (InputStream ignored = unknown.getInputStream()) {
            assertThat(unknown.getMetadata().getContentLength()).isNull();
            assertThat(unknown.getMetadata().getLastModified()).isNull();
            assertThat(unknown.getMetadata().getUserMetadata()).isEmpty();
        }
        StorageResult empty = storageService.download("bucket", "empty");
        try (InputStream downloaded = empty.getInputStream()) {
            assertThat(empty.getMetadata().getContentLength()).isZero();
            assertThat(downloaded.read()).isEqualTo(-1);
        }
    }

    @Test
    void conversionFailureClosesStreamAndPreservesCloseError() throws Exception {
        InputStream stream = mock(InputStream.class);
        IOException closeError = new IOException("close failed");
        doThrow(closeError).when(stream).close();
        when(minioClient.getObject(any(GetObjectArgs.class))).thenReturn(
                new GetObjectResponse(Headers.of("Content-Length", "broken"), "bucket", "us-east-1", "key", stream));

        assertThatThrownBy(() -> storageService.download("bucket", "key"))
                .isInstanceOf(StorageException.class)
                .cause().isInstanceOf(IllegalArgumentException.class)
                .hasSuppressedException(closeError);
        verify(stream).close();
        verify(minioClient, never()).statObject(any(StatObjectArgs.class));
    }

    @Test
    void negativeLengthClosesStream() throws Exception {
        InputStream stream = mock(InputStream.class);
        when(minioClient.getObject(any(GetObjectArgs.class))).thenReturn(
                new GetObjectResponse(Headers.of("Content-Length", "-1"), "bucket", "us-east-1", "key", stream));

        assertThatThrownBy(() -> storageService.download("bucket", "key"))
                .isInstanceOf(StorageException.class)
                .hasCauseInstanceOf(IllegalArgumentException.class);
        verify(stream).close();
    }

    @Test
    void testDownloadObjectNotFound() throws Exception {
        String bucket = "test-bucket";
        String key = "non-existent-file.txt";
        
        // 模拟对象不存在
        ErrorResponse errorResponse = mock(ErrorResponse.class);
        when(errorResponse.code()).thenReturn("NoSuchKey");
        
        ErrorResponseException exception = new ErrorResponseException(
                errorResponse, null, "servletPath"
        );
        
        when(minioClient.getObject(any(GetObjectArgs.class))).thenThrow(exception);
        
        // 验证抛出异常
        assertThatThrownBy(() -> storageService.download(bucket, key))
                .isInstanceOf(StorageException.class)
                .hasMessageContaining("not found");
    }
    
    @Test
    void testDownloadBucketNotFound() throws Exception {
        String bucket = "non-existent-bucket";
        String key = "test-file.txt";
        
        // 模拟桶不存在
        ErrorResponse errorResponse = mock(ErrorResponse.class);
        when(errorResponse.code()).thenReturn("NoSuchBucket");
        
        ErrorResponseException exception = new ErrorResponseException(
                errorResponse, null, "servletPath"
        );
        
        when(minioClient.getObject(any(GetObjectArgs.class))).thenThrow(exception);
        
        // 验证抛出异常
        assertThatThrownBy(() -> storageService.download(bucket, key))
                .isInstanceOf(StorageException.class)
                .hasMessageContaining("not found");
    }
}

