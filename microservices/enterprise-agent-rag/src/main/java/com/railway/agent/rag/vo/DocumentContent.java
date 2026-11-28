package com.railway.agent.rag.vo;

import java.io.InputStream;

/** 受租户和密级校验后返回的文档内容流。 */
public record DocumentContent(InputStream input, String fileName, String contentType, long size) {
}
