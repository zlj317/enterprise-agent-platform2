package com.railway.agent.rag.repository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** 知识切片检索仓库；租户、可见性和密级条件在 SQL 中强制生效。 */
@Repository
public class RagRepository {
    /** JDBC 模板。 */
    private final JdbcTemplate jdbc;

    /** 注入 JDBC 模板。 */
    public RagRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 查询当前租户启用且当前身份可见的知识集，供未指定知识集的调试检索使用。 */
    public List<Long> visibleDatasets(long tenantId, boolean privileged) {
        return jdbc.queryForList("""
                SELECT dataset_id FROM kb_dataset
                WHERE tenant_id=? AND del_flag=0 AND status=1 AND (visibility='TENANT' OR ?=1)
                ORDER BY dataset_id
                """, Long.class, tenantId, privileged ? 1 : 0);
    }

    /** 归档过期文档及其切片，返回文档影响条数；物理文件由对象存储生命周期管理。 */
    public int archiveDocuments(long tenantId, java.time.LocalDateTime cutoff) {
        jdbc.update("""
                UPDATE kb_chunk SET del_flag=1,update_time=CURRENT_TIMESTAMP
                WHERE tenant_id=? AND del_flag=0 AND doc_id IN (
                    SELECT doc_id FROM kb_document WHERE tenant_id=? AND del_flag=0 AND create_time<?
                )
                """, tenantId, tenantId, cutoff);
        return jdbc.update("""
                UPDATE kb_document SET del_flag=1,archive_status='ARCHIVED',update_time=CURRENT_TIMESTAMP
                WHERE tenant_id=? AND del_flag=0 AND create_time<?
                """, tenantId, cutoff);
    }

    /** 查询当前租户可见且文档已就绪的切片。 */
    public List<Map<String, Object>> chunks(long tenantId, List<Long> datasetIds, boolean privileged) {
        // 占位符只由知识集数量生成，所有租户和可见性值继续使用绑定参数。
        String placeholders = String.join(",", datasetIds.stream().map(id -> "?").toList());
        List<Object> params = new ArrayList<>();
        params.add(tenantId);
        params.add(tenantId);
        params.add(tenantId);
        params.addAll(datasetIds);
        params.add(privileged ? 1 : 0);
        params.add(privileged ? 1 : 0);
        return jdbc.queryForList("""
                SELECT c.*,d.file_name,d.doc_id,d.data_level FROM kb_chunk c
                JOIN kb_document d ON d.doc_id=c.doc_id AND d.dataset_id=c.dataset_id
                JOIN kb_dataset k ON k.dataset_id=c.dataset_id
                WHERE c.tenant_id=? AND d.tenant_id=? AND k.tenant_id=?
                AND c.dataset_id IN (""" + placeholders + """
                ) AND c.del_flag=0 AND c.status=1 AND d.del_flag=0 AND k.del_flag=0
                AND k.status=1 AND d.parse_status='READY' AND d.review_status='APPROVED'
                AND (k.visibility='TENANT' OR ?=1) AND (d.data_level<>'CONFIDENTIAL' OR ?=1)
                ORDER BY c.create_time DESC,c.chunk_id DESC LIMIT 500
                """, params.toArray());
    }
}
