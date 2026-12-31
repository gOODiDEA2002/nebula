package io.nebula.storage.minio;

import io.minio.*;
import io.minio.errors.*;
import io.minio.http.Method;
import io.minio.messages.Bucket;
import io.minio.messages.Item;
import io.nebula.storage.core.StorageService;
import io.nebula.storage.core.exception.StorageException;
import io.nebula.storage.core.model.ObjectMetadata;
import io.nebula.storage.core.model.ObjectSummary;
import io.nebula.storage.core.model.StorageResult;
import okhttp3.Headers;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * MinIO存储服务实现
 */
public class MinIOStorageService implements StorageService {
    
    private static final Logger log = LoggerFactory.getLogger(MinIOStorageService.class);
    
    private final MinioClient minioClient;
    private final Set<String> knownBuckets = ConcurrentHashMap.newKeySet();
    
    /**
     * 用于生成文件访问URL的基础地址
     */
    private String accessBaseUrl;
    
    @Autowired
    public MinIOStorageService(MinioClient minioClient) {
        this.minioClient = minioClient;
    }
    
    /**
     * 构造函数（带访问基础URL）
     *
     * @param minioClient MinIO客户端
     * @param accessBaseUrl 用于生成文件访问URL的基础地址（domain或endpoint）
     */
    public MinIOStorageService(MinioClient minioClient, String accessBaseUrl) {
        this.minioClient = minioClient;
        this.accessBaseUrl = accessBaseUrl;
    }
    
    /**
     * 生成文件访问URL
     *
     * @param bucket 存储桶名称
     * @param key 对象键
     * @return 文件访问URL，如果未配置accessBaseUrl则返回null
     */
    public String generateAccessUrl(String bucket, String key) {
        if (accessBaseUrl == null || accessBaseUrl.isBlank()) {
            return null;
        }
        String baseUrl = accessBaseUrl.endsWith("/") ? accessBaseUrl.substring(0, accessBaseUrl.length() - 1) : accessBaseUrl;
        return baseUrl + "/" + bucket + "/" + key;
    }
    
    @Override
    public StorageResult upload(String bucket, String key, InputStream inputStream, ObjectMetadata metadata) {
        try {
            ensureBucket(bucket);
            
            // 构建上传参数
            PutObjectArgs.Builder builder = PutObjectArgs.builder()
                    .bucket(bucket)
                    .object(key)
                    .stream(inputStream, metadata.getContentLength(), -1);
            
            // 设置内容类型
            if (metadata.getContentType() != null) {
                builder.contentType(metadata.getContentType());
            }
            
            // 设置用户元数据
            if (metadata.getUserMetadata() != null && !metadata.getUserMetadata().isEmpty()) {
                Map<String, String> headers = new HashMap<>();
                for (Map.Entry<String, String> entry : metadata.getUserMetadata().entrySet()) {
                    headers.put("x-amz-meta-" + entry.getKey(), entry.getValue());
                }
                builder.headers(headers);
            }
            
            // 执行上传
            ObjectWriteResponse response = minioClient.putObject(builder.build());
            
            // 生成访问URL
            String accessUrl = generateAccessUrl(bucket, key);
            
            log.info("文件上传成功: bucket={}, key={}, etag={}, url={}", bucket, key, response.etag(), accessUrl);
            
            return StorageResult.builder()
                    .success(true)
                    .bucket(bucket)
                    .key(key)
                    .etag(response.etag())
                    .versionId(response.versionId())
                    .url(accessUrl)
                    .build();
                    
        } catch (MinioException e) {
            log.error("MinIO上传失败: bucket={}, key={}", bucket, key, e);
            throw StorageException.uploadFailed(bucket, key, e.getMessage(), e);
        } catch (Exception e) {
            log.error("上传文件失败: bucket={}, key={}", bucket, key, e);
            throw StorageException.uploadFailed(bucket, key, e.getMessage(), e);
        }
    }
    
    @Override
    public StorageResult upload(String bucket, String key, byte[] content, ObjectMetadata metadata) {
        metadata.setContentLength((long) content.length);
        return upload(bucket, key, new ByteArrayInputStream(content), metadata);
    }
    
    @Override
    public StorageResult download(String bucket, String key) {
        try {
            // 获取对象
            GetObjectArgs args = GetObjectArgs.builder()
                    .bucket(bucket)
                    .object(key)
                    .build();
            
            GetObjectResponse response = minioClient.getObject(args);
            try {
                // 元数据和正文必须来自同一次 GET，避免下载期间对象被覆盖。
                StorageResult result = StorageResult.builder()
                        .success(true)
                        .bucket(bucket)
                        .key(key)
                        .inputStream(response)
                        .metadata(downloadMetadata(response.headers()))
                        .build();
                log.info("文件下载成功: bucket={}, key={}", bucket, key);
                return result;
            } catch (RuntimeException | Error failure) {
                try {
                    response.close();
                } catch (Exception closeError) {
                    failure.addSuppressed(closeError);
                }
                throw failure;
            }
        } catch (ErrorResponseException e) {
            if ("NoSuchKey".equals(e.errorResponse().code())) {
                throw StorageException.objectNotFound(bucket, key);
            } else if ("NoSuchBucket".equals(e.errorResponse().code())) {
                throw StorageException.bucketNotFound(bucket);
            } else {
                log.error("MinIO下载失败: bucket={}, key={}", bucket, key, e);
                throw StorageException.downloadFailed(bucket, key, e.getMessage(), e);
            }
        } catch (Exception e) {
            log.error("下载文件失败: bucket={}, key={}", bucket, key, e);
            throw StorageException.downloadFailed(bucket, key, e.getMessage(), e);
        }
    }
    
    private ObjectMetadata downloadMetadata(Headers headers) {
        ObjectMetadata metadata = new ObjectMetadata();
        metadata.setContentType(headers.get("Content-Type"));
        String length = headers.get("Content-Length");
        if (length != null) {
            if (length.isEmpty() || !length.chars().allMatch(c -> c >= '0' && c <= '9')) {
                throw new IllegalArgumentException("无效的 Content-Length");
            }
            metadata.setContentLength(Long.parseLong(length));
        }
        String etag = headers.get("ETag");
        if (etag != null) {
            metadata.setEtag(etag.replace("\"", ""));
        }
        String modified = headers.get("Last-Modified");
        if (modified != null) {
            ZonedDateTime time = ZonedDateTime.parse(modified, Time.HTTP_HEADER_DATE_FORMAT);
            metadata.setLastModified(LocalDateTime.ofInstant(time.toInstant(), ZoneId.systemDefault()));
        }
        String prefix = "x-amz-meta-";
        for (String name : headers.names()) {
            String normalized = name.toLowerCase(Locale.ROOT);
            if (normalized.startsWith(prefix)) {
                metadata.getUserMetadata().put(normalized.substring(prefix.length()), headers.get(name));
            }
        }
        return metadata;
    }

    @Override
    public StorageResult delete(String bucket, String key) {
        try {
            RemoveObjectArgs args = RemoveObjectArgs.builder()
                    .bucket(bucket)
                    .object(key)
                    .build();
            
            minioClient.removeObject(args);
            
            log.info("文件删除成功: bucket={}, key={}", bucket, key);
            
            return StorageResult.builder()
                    .success(true)
                    .bucket(bucket)
                    .key(key)
                    .build();
                    
        } catch (Exception e) {
            log.error("删除文件失败: bucket={}, key={}", bucket, key, e);
            throw StorageException.deleteFailed(bucket, key, e.getMessage(), e);
        }
    }
    
    @Override
    public StorageResult copy(String sourceBucket, String sourceKey, String targetBucket, String targetKey) {
        try {
            ensureBucket(targetBucket);
            
            CopySource source = CopySource.builder()
                    .bucket(sourceBucket)
                    .object(sourceKey)
                    .build();
            
            CopyObjectArgs args = CopyObjectArgs.builder()
                    .bucket(targetBucket)
                    .object(targetKey)
                    .source(source)
                    .build();
            
            ObjectWriteResponse response = minioClient.copyObject(args);
            
            log.info("文件复制成功: {}:{} -> {}:{}", sourceBucket, sourceKey, targetBucket, targetKey);
            
            return StorageResult.builder()
                    .success(true)
                    .bucket(targetBucket)
                    .key(targetKey)
                    .etag(response.etag())
                    .build();
                    
        } catch (Exception e) {
            log.error("复制文件失败: {}:{} -> {}:{}", sourceBucket, sourceKey, targetBucket, targetKey, e);
            throw new StorageException("文件复制失败: " + e.getMessage(), e);
        }
    }
    
    @Override
    public String generatePresignedUrl(String bucket, String key, Duration expiration) {
        try {
            GetPresignedObjectUrlArgs args = GetPresignedObjectUrlArgs.builder()
                    .method(Method.GET)
                    .bucket(bucket)
                    .object(key)
                    .expiry((int) expiration.getSeconds())
                    .build();
            
            return minioClient.getPresignedObjectUrl(args);
            
        } catch (Exception e) {
            log.error("生成预签名URL失败: bucket={}, key={}", bucket, key, e);
            throw new StorageException("生成预签名URL失败: " + e.getMessage(), e);
        }
    }
    
    @Override
    public List<ObjectSummary> listObjects(String bucket, String prefix) {
        return listObjects(bucket, prefix, 1000, null);
    }
    
    @Override
    public List<ObjectSummary> listObjects(String bucket, String prefix, int maxKeys, String marker) {
        try {
            ListObjectsArgs.Builder builder = ListObjectsArgs.builder()
                    .bucket(bucket)
                    .recursive(true)
                    .maxKeys(maxKeys);
            
            if (prefix != null) {
                builder.prefix(prefix);
            }
            
            if (marker != null) {
                builder.startAfter(marker);
            }
            
            Iterator<Result<Item>> results = minioClient.listObjects(builder.build()).iterator();
            List<ObjectSummary> objects = new ArrayList<>();
            // SDK 的 maxKeys 只限制单页，hasNext() 可能发起下一页请求。
            while (objects.size() < maxKeys && results.hasNext()) {
                Item item = results.next().get();
                LocalDateTime lastModified = item.isDir() ? null
                        : LocalDateTime.ofInstant(item.lastModified().toInstant(), ZoneId.systemDefault());
                
                ObjectSummary summary = ObjectSummary.builder()
                        .bucket(bucket)
                        .key(item.objectName())
                        .size(item.size())
                        .lastModified(lastModified)
                        .etag(item.etag())
                        .storageClass(item.storageClass())
                        .directory(item.isDir())
                        .build();
                
                objects.add(summary);
            }
            
            return objects;
            
        } catch (Exception e) {
            log.error("列出对象失败: bucket={}, prefix={}", bucket, prefix, e);
            throw new StorageException("列出对象失败: " + e.getMessage(), e);
        }
    }
    
    @Override
    public boolean bucketExists(String bucket) {
        try {
            BucketExistsArgs args = BucketExistsArgs.builder()
                    .bucket(bucket)
                    .build();
            
            return minioClient.bucketExists(args);
            
        } catch (Exception e) {
            log.error("检查bucket是否存在失败: bucket={}", bucket, e);
            return false;
        }
    }
    
    @Override
    public void createBucket(String bucket) {
        try {
            MakeBucketArgs args = MakeBucketArgs.builder()
                    .bucket(bucket)
                    .build();
            
            minioClient.makeBucket(args);
            knownBuckets.add(bucket);
            
            log.info("创建bucket成功: bucket={}", bucket);
            
        } catch (Exception e) {
            log.error("创建bucket失败: bucket={}", bucket, e);
            throw new StorageException("创建bucket失败: " + e.getMessage(), e);
        }
    }
    
    /**
     * 确保 bucket 存在，使用本地缓存跳过已确认的重复检查
     */
    private void ensureBucket(String bucket) {
        if (knownBuckets.contains(bucket)) {
            return;
        }
        if (!bucketExists(bucket)) {
            createBucket(bucket);
        } else {
            knownBuckets.add(bucket);
        }
    }
    
    @Override
    public void deleteBucket(String bucket) {
        try {
            RemoveBucketArgs args = RemoveBucketArgs.builder()
                    .bucket(bucket)
                    .build();
            
            minioClient.removeBucket(args);
            knownBuckets.remove(bucket);
            
            log.info("删除bucket成功: bucket={}", bucket);
            
        } catch (Exception e) {
            log.error("删除bucket失败: bucket={}", bucket, e);
            throw new StorageException("删除bucket失败: " + e.getMessage(), e);
        }
    }
    
    @Override
    public ObjectMetadata getObjectMetadata(String bucket, String key) {
        try {
            StatObjectArgs args = StatObjectArgs.builder()
                    .bucket(bucket)
                    .object(key)
                    .build();
            
            StatObjectResponse response = minioClient.statObject(args);
            
            ObjectMetadata metadata = new ObjectMetadata();
            metadata.setContentType(response.contentType());
            if (response.size() >= 0) {
                metadata.setContentLength(response.size());
            }
            metadata.setEtag(response.etag());
            if (response.lastModified() != null) {
                metadata.setLastModified(LocalDateTime.ofInstant(response.lastModified().toInstant(), ZoneId.systemDefault()));
            }
            // SDK 已将用户元数据键转为小写并移除一次 x-amz-meta- 前缀。
            metadata.getUserMetadata().putAll(response.userMetadata());
            return metadata;
            
        } catch (Exception e) {
            log.error("获取对象元数据失败: bucket={}, key={}", bucket, key, e);
            throw new StorageException("获取对象元数据失败: " + e.getMessage(), e);
        }
    }
    
    @Override
    public boolean objectExists(String bucket, String key) {
        try {
            getObjectMetadata(bucket, key);
            return true;
        } catch (StorageException e) {
            if (StorageException.OBJECT_NOT_FOUND.equals(e.getErrorCode())) {
                return false;
            }
            throw e;
        }
    }
}
