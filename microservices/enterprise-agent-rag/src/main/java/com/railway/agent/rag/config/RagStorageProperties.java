package com.railway.agent.rag.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** RAG 文档存储和上传限制；演示默认本地磁盘，生产通过环境变量切换 MinIO。 */
@ConfigurationProperties(prefix = "app.rag")
public class RagStorageProperties {
    /** 存储模式，只接受 local 或 minio。 */
    private String storageMode = "local";
    /** 本地对象根目录。 */
    private String localDir = "./data/microservices-rag";
    /** MinIO 服务地址。 */
    private String minioEndpoint = "http://127.0.0.1:19000";
    /** MinIO 访问密钥。 */
    private String minioAccessKey = "";
    /** MinIO 秘密密钥。 */
    private String minioSecretKey = "";
    /** MinIO 文档桶。 */
    private String minioBucket = "rag-documents";
    /** 预览签名有效期，单位秒。 */
    private int presignSeconds = 300;
    /** 单文件上限，单位 MB。 */
    private long maxFileSizeMb = 200;
    /** 单批次文件数上限。 */
    private int maxBatchFiles = 500;
    /** 单批次总大小上限，单位 MB。 */
    private long maxBatchSizeMb = 2048;

    /** 读取存储模式。 */
    public String getStorageMode() {
        return storageMode;
    }

    /** 设置存储模式。 */
    public void setStorageMode(String storageMode) {
        this.storageMode = storageMode;
    }

    /** 读取本地根目录。 */
    public String getLocalDir() {
        return localDir;
    }

    /** 设置本地根目录。 */
    public void setLocalDir(String localDir) {
        this.localDir = localDir;
    }

    /** 读取 MinIO 地址。 */
    public String getMinioEndpoint() {
        return minioEndpoint;
    }

    /** 设置 MinIO 地址。 */
    public void setMinioEndpoint(String minioEndpoint) {
        this.minioEndpoint = minioEndpoint;
    }

    /** 读取 MinIO 访问密钥。 */
    public String getMinioAccessKey() {
        return minioAccessKey;
    }

    /** 设置 MinIO 访问密钥。 */
    public void setMinioAccessKey(String minioAccessKey) {
        this.minioAccessKey = minioAccessKey;
    }

    /** 读取 MinIO 秘密密钥。 */
    public String getMinioSecretKey() {
        return minioSecretKey;
    }

    /** 设置 MinIO 秘密密钥。 */
    public void setMinioSecretKey(String minioSecretKey) {
        this.minioSecretKey = minioSecretKey;
    }

    /** 读取文档桶名。 */
    public String getMinioBucket() {
        return minioBucket;
    }

    /** 设置文档桶名。 */
    public void setMinioBucket(String minioBucket) {
        this.minioBucket = minioBucket;
    }

    /** 读取预览签名有效期。 */
    public int getPresignSeconds() {
        return presignSeconds;
    }

    /** 设置预览签名有效期。 */
    public void setPresignSeconds(int presignSeconds) {
        this.presignSeconds = presignSeconds;
    }

    /** 读取单文件上限。 */
    public long getMaxFileSizeMb() {
        return maxFileSizeMb;
    }

    /** 设置单文件上限。 */
    public void setMaxFileSizeMb(long maxFileSizeMb) {
        this.maxFileSizeMb = maxFileSizeMb;
    }

    /** 读取批次文件数上限。 */
    public int getMaxBatchFiles() {
        return maxBatchFiles;
    }

    /** 设置批次文件数上限。 */
    public void setMaxBatchFiles(int maxBatchFiles) {
        this.maxBatchFiles = maxBatchFiles;
    }

    /** 读取批次总大小上限。 */
    public long getMaxBatchSizeMb() {
        return maxBatchSizeMb;
    }

    /** 设置批次总大小上限。 */
    public void setMaxBatchSizeMb(long maxBatchSizeMb) {
        this.maxBatchSizeMb = maxBatchSizeMb;
    }
}
