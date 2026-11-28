package com.railway.agent.rag.vo;

import java.util.List;

/** 文档批次上传回执。 */
public record DocumentUploadVO(long taskId, List<DocumentVO> documents) {
}
