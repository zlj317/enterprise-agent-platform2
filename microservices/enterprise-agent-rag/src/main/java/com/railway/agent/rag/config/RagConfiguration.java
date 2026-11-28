package com.railway.agent.rag.config;

import com.railway.agent.common.ResourceCatalog;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** RAG 域资源目录；文档和切片必须通过解析流程写入。 */
@Configuration
@EnableConfigurationProperties(RagStorageProperties.class)
public class RagConfiguration {
    /**
     * 注册知识集、文档、切片和归档资源。
     *
     * @return 带主键白名单和只读标记的资源目录
     */
    @Bean
    public ResourceCatalog resourceCatalog() {
        return new ResourceCatalog()
                // 知识集允许通过通用资源接口维护，表名和主键仍由白名单固定。
                .register("datasets", "kb_dataset", "dataset_id", false)
                // 文档必须经过上传解析流程写入，禁止通用 CRUD 绕过解析状态。
                .register("documents", "kb_document", "doc_id", true)
                // 切片由解析器生成，禁止手工修改导致引用与正文不一致。
                .register("chunks", "kb_chunk", "chunk_id", true)
                // 归档证据只读，保留可追溯的原始操作记录；新键与前端资源目录保持一致。
                .register("archive-logs", "kb_archive_log", "archive_id", true)
                // 旧 archives 键仅作为兼容别名，不改变归档事实仍由调度服务写入的边界。
                .register("archives", "kb_archive_log", "archive_id", true);
    }
}
