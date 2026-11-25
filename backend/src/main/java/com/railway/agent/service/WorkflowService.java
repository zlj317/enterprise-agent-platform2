package com.railway.agent.service;

import com.railway.agent.common.ApiException;
import com.railway.agent.security.AuditService;
import com.railway.agent.security.AuthUser;
import com.railway.agent.security.PermissionService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 文档任务控制服务。本服务负责用户可见的状态流转，
 * KnowledgeService 负责协作式工作线程检查和文档重新排队。
 */
@Service
public class WorkflowService {
    /** 读取任务和文档状态，并写入暂停、恢复、取消流转。 */
    private final JdbcTemplate jdbc;
    /** 将所有操作限制给知识库管理员。 */
    private final PermissionService permissions;
    /** 暂停任务恢复时重新排队未完成的文档。 */
    private final KnowledgeService knowledge;
    /** 将每次手动生命周期操作写入租户审计链。 */
    private final AuditService audit;

    /** 注入持久化、授权、文档接入和审计协作者。 */
    public WorkflowService(JdbcTemplate jdbc, PermissionService permissions, KnowledgeService knowledge, AuditService audit) {
        this.jdbc = jdbc;
        this.permissions = permissions;
        this.knowledge = knowledge;
        this.audit = audit;
    }

    /** 返回任务进度以及属于该批次的租户所有文档。 */
    public Map<String, Object> detail(AuthUser user, long taskId) {
        permissions.require(user, "kb:manage");
        Map<String, Object> task = task(taskId, user.tenantId());
        Map<String, Object> result = new LinkedHashMap<>(task);
        // 任务字段放在前面，再附加精简的文档级投影。
        result.put("documents", jdbc.queryForList("""
                SELECT doc_id,file_name,file_type,parse_status,parse_msg,chunk_count,create_time,update_time
                FROM kb_document WHERE task_id=? AND tenant_id=? AND del_flag=0 ORDER BY create_time
                """, taskId, user.tenantId()));
        return result;
    }

    /** 将 RUNNING 转为 PAUSED；工作线程会在解析步骤之间观察状态。 */
    public Map<String, Object> pause(AuthUser user, long taskId) {
        permissions.require(user, "kb:manage");
        Map<String, Object> task = task(taskId, user.tenantId());
        // 更新前先校验状态，以返回确定的 409 冲突响应。
        if (!"RUNNING".equals(task.get("state"))) {
            throw ApiException.conflict("Only running tasks can be paused");
        }
        // 暂停是协作式的：已经运行的解析器会在下一个检查点停止。
        jdbc.update("UPDATE agt_workflow_task SET state='PAUSED',update_time=? WHERE task_id=? AND tenant_id=?",
                LocalDateTime.now(), taskId, user.tenantId());
        audit.record(user, "WORKFLOW_PAUSE", "WORKFLOW", String.valueOf(taskId), Map.of());
        return detail(user, taskId);
    }

    /** 将 PAUSED 转为 RUNNING，并重新排队所有未完成文档。 */
    public Map<String, Object> resume(AuthUser user, long taskId) {
        permissions.require(user, "kb:manage");
        Map<String, Object> task = task(taskId, user.tenantId());
        if (!"PAUSED".equals(task.get("state"))) {
            throw ApiException.conflict("Only paused tasks can be resumed");
        }
        // KnowledgeService 也可能被直接调用，因此会重复执行归属和状态校验。
        int queued = knowledge.resumeTaskDocuments(user, taskId);
        audit.record(user, "WORKFLOW_RESUME", "WORKFLOW", String.valueOf(taskId), Map.of("queued", queued));
        return detail(user, taskId);
    }

    /** 取消活跃任务，并移除未完成文档的切片。 */
    public Map<String, Object> cancel(AuthUser user, long taskId) {
        permissions.require(user, "kb:manage");
        Map<String, Object> task = task(taskId, user.tenantId());
        if (!"RUNNING".equals(task.get("state")) && !"PAUSED".equals(task.get("state"))) {
            throw ApiException.conflict("Only active tasks can be cancelled");
        }
        LocalDateTime now = LocalDateTime.now();
        // 先写入终态任务状态，让协作式工作线程尽快观察到取消信号。
        jdbc.update("UPDATE agt_workflow_task SET state='CANCELLED',end_time=?,update_time=? WHERE task_id=? AND tenant_id=?",
                now, now, taskId, user.tenantId());
        // READY 文档保持可用；未完成文档立即变为失败。
        jdbc.update("UPDATE kb_document SET parse_status='FAILED',parse_msg='解析任务已取消',chunk_count=0,update_time=? WHERE task_id=? AND tenant_id=? AND parse_status<>'READY'",
                now, taskId, user.tenantId());
        // 删除部分切片，防止已取消内容出现在检索结果中。
        jdbc.update("DELETE FROM kb_chunk WHERE tenant_id=? AND doc_id IN (SELECT doc_id FROM kb_document WHERE task_id=? AND tenant_id=? AND parse_status='FAILED')",
                user.tenantId(), taskId, user.tenantId());
        audit.record(user, "WORKFLOW_CANCEL", "WORKFLOW", String.valueOf(taskId), Map.of());
        return detail(user, taskId);
    }

    /** 所有生命周期流转共用的租户级任务查询。 */
    private Map<String, Object> task(long taskId, long tenantId) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM agt_workflow_task WHERE task_id=? AND tenant_id=? AND del_flag=0",
                taskId, tenantId);
        if (rows.isEmpty()) {
            throw ApiException.notFound("Workflow task not found");
        }
        return rows.get(0);
    }
}
