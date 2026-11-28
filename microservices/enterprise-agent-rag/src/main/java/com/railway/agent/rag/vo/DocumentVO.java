package com.railway.agent.rag.vo;

import java.time.LocalDateTime;

/** 文档列表和上传回执使用的稳定字段，绝不暴露对象存储键或本地路径。 */
public record DocumentVO(long docId, long datasetId, Long taskId, String fileName, String fileType,
                         long fileSize, String parseStatus, String parseMsg, int chunkCount,
                         String dataLevel, String reviewStatus, String archiveStatus,
                         LocalDateTime createTime, LocalDateTime updateTime, boolean duplicate) {
}
