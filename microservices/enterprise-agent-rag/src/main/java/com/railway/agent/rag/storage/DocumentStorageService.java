package com.railway.agent.rag.storage;

import com.railway.agent.contract.IdGenerator;
import com.railway.agent.rag.config.RagStorageProperties;
import io.minio.GetObjectArgs;
import io.minio.GetPresignedObjectUrlArgs;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import io.minio.RemoveObjectArgs;
import io.minio.http.Method;
import org.springframework.stereotype.Component;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Locale;

/** 文档对象存储适配层；本地与 MinIO 使用同一对象键契约，业务层不感知存储实现。 */
@Component
public class DocumentStorageService {
    /** 存储配置。 */
    private final RagStorageProperties properties;
    /** 本地模式规范化后的根目录。 */
    private final Path localRoot;
    /** MinIO 客户端，本地模式为 null。 */
    private final MinioClient minio;
    /** 是否启用 MinIO。 */
    private final boolean objectStorage;
    /** 本地预览签名器。 */
    private final PreviewSignatureService previewSigner;

    /** 根据配置创建本地目录或 MinIO 客户端，但不在启动时强制连接中间件。 */
    public DocumentStorageService(RagStorageProperties properties, PreviewSignatureService previewSigner) throws IOException {
        this.properties = properties;
        this.previewSigner = previewSigner;
        String mode = properties.getStorageMode() == null ? "local" : properties.getStorageMode().trim().toLowerCase(Locale.ROOT);
        if (!"local".equals(mode) && !"minio".equals(mode)) {
            throw new IllegalArgumentException("RAG storage mode must be local or minio");
        }
        this.objectStorage = "minio".equals(mode);
        this.localRoot = objectStorage ? null : Path.of(properties.getLocalDir()).toAbsolutePath().normalize();
        if (!objectStorage) {
            Files.createDirectories(localRoot);
        }
        this.minio = objectStorage ? MinioClient.builder()
                .endpoint(properties.getMinioEndpoint())
                .credentials(properties.getMinioAccessKey(), properties.getMinioSecretKey())
                .build() : null;
    }

    /**
     * 流式保存上传文件并计算 SHA-256，避免把超大文件一次性读入 JVM 堆。
     *
     * @param tenantId 当前租户
     * @param datasetId 当前知识集
     * @param file 原始上传文件
     * @return 对象键、摘要、大小和内容类型
     */
    public StoredFile store(long tenantId, long datasetId, MultipartFile file) {
        Path temporary = null;
        String objectKey = objectKey(tenantId, datasetId, safeName(file.getOriginalFilename()));
        try {
            temporary = Files.createTempFile("rag-upload-", ".part");
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            // 摘要流与临时文件写入同时完成，后续校验和与对象内容保证一致。
            try (InputStream input = file.getInputStream();
                 DigestOutputStream output = new DigestOutputStream(Files.newOutputStream(temporary), digest)) {
                input.transferTo(output);
            }
            long size = Files.size(temporary);
            String hash = HexFormat.of().formatHex(digest.digest());
            String contentType = file.getContentType() == null ? "application/octet-stream" : file.getContentType();
            if (objectStorage) {
                ensureBucket();
                // MinIO 直接消费临时文件流，不在 SDK 外复制一份完整字节数组。
                try (InputStream input = Files.newInputStream(temporary)) {
                    minio.putObject(PutObjectArgs.builder().bucket(properties.getMinioBucket())
                            .object(objectKey).stream(input, size, -1).contentType(contentType).build());
                }
            } else {
                Path target = resolveLocal(objectKey);
                Files.createDirectories(target.getParent());
                Files.copy(temporary, target, StandardCopyOption.REPLACE_EXISTING);
            }
            return new StoredFile(objectKey, hash, size, contentType);
        } catch (Exception ex) {
            // 上传失败时尽力清理已写入对象，避免产生无法被数据库追踪的孤儿文件。
            try {
                delete(objectKey);
            } catch (Exception ignored) {
                // 原异常信息更接近根因，清理失败只记录在后续存储巡检中。
            }
            throw new IllegalStateException("Unable to store document", ex);
        } finally {
            if (temporary != null) {
                try {
                    Files.deleteIfExists(temporary);
                } catch (IOException ignored) {
                    // 临时文件由操作系统或容器层定期清理，不影响已提交对象。
                }
            }
        }
    }

    /** 打开对象内容流；调用方必须关闭返回流。 */
    public InputStream open(String objectKey) throws Exception {
        if (objectStorage) {
            return minio.getObject(GetObjectArgs.builder().bucket(properties.getMinioBucket())
                    .object(objectKey).build());
        }
        return Files.newInputStream(resolveLocal(objectKey));
    }

    /** 删除对象；用于重复上传清理和失败补偿。 */
    public void delete(String objectKey) throws Exception {
        if (objectStorage) {
            minio.removeObject(RemoveObjectArgs.builder().bucket(properties.getMinioBucket())
                    .object(objectKey).build());
        } else {
            Files.deleteIfExists(resolveLocal(objectKey));
        }
    }

    /** 生成受租户文档校验保护的下载地址；MinIO 返回短期预签名 URL。 */
    public String downloadUrl(long tenantId, long datasetId, long docId, String objectKey) throws Exception {
        if (!objectStorage) {
            // 本地内容通过带 HMAC 参数的公开接口读取，不暴露磁盘绝对路径。
            long expires = Instant.now().plusSeconds(Math.max(60, properties.getPresignSeconds())).getEpochSecond();
            String signature = previewSigner.sign(tenantId, docId, expires);
            return "/api/v1/kb/documents/" + docId + "/content?tenantId=" + tenantId
                    + "&expires=" + expires + "&signature=" + signature;
        }
        return minio.getPresignedObjectUrl(GetPresignedObjectUrlArgs.builder()
                .method(Method.GET).bucket(properties.getMinioBucket()).object(objectKey)
                .expiry(Math.max(60, properties.getPresignSeconds())).build());
    }

    /** MinIO 首次上传时幂等创建文档桶。 */
    private void ensureBucket() throws Exception {
        String bucket = properties.getMinioBucket();
        if (minio.bucketExists(io.minio.BucketExistsArgs.builder().bucket(bucket).build())) {
            return;
        }
        try {
            minio.makeBucket(io.minio.MakeBucketArgs.builder().bucket(bucket).build());
        } catch (io.minio.errors.ErrorResponseException ex) {
            // 多实例并发创建时只有已拥有或已存在错误可以安全忽略。
            String code = ex.errorResponse() == null ? "" : ex.errorResponse().code();
            if (!"BucketAlreadyOwnedByYou".equals(code) && !"BucketAlreadyExists".equals(code)) {
                throw ex;
            }
        }
    }

    /** 生成租户和知识集隔离的对象键，并附加全局唯一文件名。 */
    private String objectKey(long tenantId, long datasetId, String safeName) {
        return tenantId + "/" + datasetId + "/" + IdGenerator.next() + "_" + safeName;
    }

    /** 剥离客户端路径并限制文件名长度，阻断路径穿越和异常超长键。 */
    private String safeName(String original) {
        String value = original == null || original.isBlank() ? "document" : original.replace('\\', '/');
        value = value.substring(value.lastIndexOf('/') + 1).replaceAll("[^\\p{L}\\p{Nd}._-]", "_");
        value = value.replaceAll("\\.{2,}", ".");
        return value.length() <= 180 ? value : value.substring(value.length() - 180);
    }

    /** 解析本地对象键并验证仍位于配置根目录内。 */
    private Path resolveLocal(String objectKey) {
        Path target = localRoot.resolve(objectKey).normalize();
        if (!target.startsWith(localRoot)) {
            throw new IllegalArgumentException("Document object path escapes storage root");
        }
        return target;
    }

    /**
     * 已存储对象的最小元数据。
     *
     * @param objectKey 存储对象键
     * @param sha256 内容摘要
     * @param size 文件字节数
     * @param contentType 客户端声明的内容类型
     */
    public record StoredFile(String objectKey, String sha256, long size, String contentType) {
    }
}
