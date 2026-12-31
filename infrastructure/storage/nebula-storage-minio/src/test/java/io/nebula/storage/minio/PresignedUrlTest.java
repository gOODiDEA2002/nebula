package io.nebula.storage.minio;

import io.minio.GetPresignedObjectUrlArgs;
import io.minio.MinioClient;
import io.minio.http.Method;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Duration;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 预签名URL功能测试
 */
@ExtendWith(MockitoExtension.class)
class PresignedUrlTest {
    
    @Mock
    private MinioClient minioClient;
    
    private MinIOStorageService storageService;
    
    @BeforeEach
    void setUp() {
        storageService = new MinIOStorageService(minioClient);
    }
    
    @Test
    void testGeneratePresignedUrl() throws Exception {
        String bucket = "test-bucket";
        String key = "test-file.txt";
        Duration expiration = Duration.ofHours(1);
        String expectedUrl = "https://minio.example.com/test-bucket/test-file.txt?X-Amz-Expires=3600";
        
        when(minioClient.getPresignedObjectUrl(any(GetPresignedObjectUrlArgs.class)))
                .thenReturn(expectedUrl);
        
        String url = storageService.generatePresignedUrl(bucket, key, expiration);
        
        assertThat(url).isEqualTo(expectedUrl);
        storageService.generatePresignedUrl(bucket, key, Duration.ofHours(24));

        var requests = ArgumentCaptor.forClass(GetPresignedObjectUrlArgs.class);
        verify(minioClient, times(2)).getPresignedObjectUrl(requests.capture());
        assertThat(requests.getAllValues()).allSatisfy(request -> {
            assertThat(request.bucket()).isEqualTo(bucket);
            assertThat(request.object()).isEqualTo(key);
            assertThat(request.method()).isEqualTo(Method.GET);
        }).extracting(GetPresignedObjectUrlArgs::expiry).containsExactly(3600, 86400);
    }
}
