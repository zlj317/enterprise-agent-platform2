package com.railway.agent.rag.vo;

/** 文档预览地址；MinIO 为预签名 URL，本地模式为受认证的内容接口。 */
public record DocumentDownloadVO(String url, String fileName, int expiresInSeconds) {
}
