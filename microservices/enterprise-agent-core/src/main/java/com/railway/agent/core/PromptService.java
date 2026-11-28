package com.railway.agent.core;

import com.railway.agent.common.AccessControl;
import com.railway.agent.common.event.OutboxRepository;
import com.railway.agent.contract.ApiException;
import com.railway.agent.contract.CallContext;
import com.railway.agent.contract.DomainEvent;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Prompt 编排域服务；负责草稿编译、版本发布、实验结论和片段渲染。 */
@Service
public class PromptService {
    /** 占位符允许单双花括号及字母、数字、下划线、点和连字符，兼容 H2 解析后的历史模板。 */
    private static final Pattern PLACEHOLDER = Pattern.compile("\\{\\{?\\s*([\\w.-]+)\\s*}}?");
    /** Prompt 领域表和审计 Outbox。 */
    private final JdbcTemplate jdbc;
    /** 跨域审计事件仓库。 */
    private final OutboxRepository outbox;

    /** 注入数据库和 Outbox。 */
    public PromptService(JdbcTemplate jdbc, OutboxRepository outbox) {
        this.jdbc = jdbc;
        this.outbox = outbox;
    }

    /** 按草稿、版本、模板优先级渲染正文，并返回缺失变量和粗略 Token 估算。 */
    public Map<String, Object> compile(CallContext context, Long templateId, Long versionId,
                                       Map<String, Object> variables, String draftContent) {
        AccessControl.require(context, "prompt:manage");
        String content;
        if (draftContent != null && !draftContent.isBlank()) {
            // 编辑器草稿优先，但不写入任何持久化版本。
            content = draftContent;
        } else if (versionId != null) {
            content = text(requireRow("SELECT content FROM agt_prompt_version WHERE version_id=? " +
                    "AND tenant_id=? AND del_flag=0", versionId, context.tenantId()).get("content"));
        } else if (templateId != null) {
            content = text(requireRow("SELECT content FROM agt_prompt_template WHERE template_id=? " +
                    "AND tenant_id=? AND del_flag=0", templateId, context.tenantId()).get("content"));
        } else {
            throw ApiException.badRequest("templateId or versionId is required");
        }
        Map<String, Object> values = variables == null ? Map.of() : variables;
        Matcher matcher = PLACEHOLDER.matcher(content);
        Set<String> required = new LinkedHashSet<>();
        StringBuilder rendered = new StringBuilder();
        while (matcher.find()) {
            String name = matcher.group(1);
            required.add(name);
            Object value = values.get(name);
            // quoteReplacement 防止变量中的美元符号或反斜杠改变替换语义。
            matcher.appendReplacement(rendered, Matcher.quoteReplacement(
                    value == null ? "{{" + name + "}}" : String.valueOf(value)));
        }
        matcher.appendTail(rendered);
        List<String> missing = required.stream().filter(name -> values.get(name) == null).toList();
        String output = rendered.toString();
        return Map.of("content", output, "variables", required, "missingVariables", missing,
                "tokenEstimate", Math.max(1, output.length() / 2), "ready", missing.isEmpty());
    }

    /** 发布租户拥有的草稿版本，并在同一事务写入审计事件。 */
    @Transactional
    public Map<String, Object> publishVersion(CallContext context, long versionId, String changeNote) {
        AccessControl.require(context, "prompt:manage");
        Map<String, Object> version = requireRow("SELECT * FROM agt_prompt_version WHERE version_id=? " +
                "AND tenant_id=? AND del_flag=0", versionId, context.tenantId());
        LocalDateTime now = LocalDateTime.now();
        jdbc.update("UPDATE agt_prompt_version SET state='PUBLISHED',published_time=?," +
                        "change_note=COALESCE(?,change_note),token_estimate=?,update_time=? " +
                        "WHERE version_id=? AND tenant_id=? AND del_flag=0", now, changeNote,
                Math.max(1, text(version.get("content")).length() / 2), now, versionId, context.tenantId());
        appendAudit(context, "PROMPT_PUBLISH", String.valueOf(versionId),
                Map.of("versionId", versionId, "templateId", number(version.get("template_id"))));
        return requireRow("SELECT * FROM agt_prompt_version WHERE version_id=? AND tenant_id=? AND del_flag=0",
                versionId, context.tenantId());
    }

    /** 结束运行中的 A/B 实验，并按两项持久化评分选出 A、B 或 DRAW。 */
    @Transactional
    public Map<String, Object> concludeExperiment(CallContext context, long experimentId) {
        AccessControl.require(context, "prompt:manage");
        Map<String, Object> experiment = requireRow("SELECT * FROM agt_prompt_abtest WHERE experiment_id=? " +
                "AND tenant_id=? AND del_flag=0", experimentId, context.tenantId());
        if (!"RUNNING".equals(text(experiment.get("state")))) {
            throw ApiException.conflict("Only running prompt experiments can be concluded");
        }
        double scoreA = decimal(experiment.get("variant_a_score"));
        double scoreB = decimal(experiment.get("variant_b_score"));
        String winner = scoreA == scoreB ? "DRAW" : scoreA > scoreB ? "A" : "B";
        LocalDateTime now = LocalDateTime.now();
        int updated = jdbc.update("UPDATE agt_prompt_abtest SET state='ENDED',winner=?,end_time=?,update_time=? " +
                        "WHERE experiment_id=? AND tenant_id=? AND state='RUNNING' AND del_flag=0", winner, now,
                now, experimentId, context.tenantId());
        if (updated != 1) {
            throw ApiException.conflict("Prompt experiment state changed during conclusion");
        }
        appendAudit(context, "PROMPT_EXPERIMENT_CONCLUDE", String.valueOf(experimentId),
                Map.of("experimentId", experimentId, "winner", winner));
        return requireRow("SELECT * FROM agt_prompt_abtest WHERE experiment_id=? AND tenant_id=? AND del_flag=0",
                experimentId, context.tenantId());
    }

    /** 列出租户片段，可按稳定片段类型过滤。 */
    public List<Map<String, Object>> fragments(CallContext context, String type) {
        AccessControl.require(context, "prompt:manage");
        if (type == null || type.isBlank()) {
            return jdbc.queryForList("SELECT * FROM agt_prompt_fragment WHERE tenant_id=? AND del_flag=0 " +
                    "ORDER BY fragment_code", context.tenantId());
        }
        return jdbc.queryForList("SELECT * FROM agt_prompt_fragment WHERE tenant_id=? AND fragment_type=? " +
                "AND del_flag=0 ORDER BY fragment_code", context.tenantId(), type);
    }

    /** 对片段执行字面量替换并增加使用次数，重复网络重试由控制器幂等保护。 */
    @Transactional
    public Map<String, Object> renderFragment(CallContext context, long fragmentId,
                                              Map<String, Object> variables) {
        AccessControl.require(context, "prompt:manage");
        Map<String, Object> fragment = requireRow("SELECT * FROM agt_prompt_fragment WHERE fragment_id=? " +
                "AND tenant_id=? AND del_flag=0", fragmentId, context.tenantId());
        String content = text(fragment.get("content"));
        Map<String, Object> values = variables == null ? Map.of() : variables;
        for (Map.Entry<String, Object> entry : values.entrySet()) {
            content = content.replace("{{" + entry.getKey() + "}}", String.valueOf(entry.getValue()));
        }
        jdbc.update("UPDATE agt_prompt_fragment SET usage_count=usage_count+1,update_time=? " +
                "WHERE fragment_id=? AND tenant_id=? AND del_flag=0", LocalDateTime.now(), fragmentId,
                context.tenantId());
        return Map.of("fragmentId", fragmentId, "content", content);
    }

    /** 查询租户拥有的单行，跨租户与不存在统一返回 404。 */
    private Map<String, Object> requireRow(String sql, Object... args) {
        List<Map<String, Object>> rows = jdbc.queryForList(sql, args);
        if (rows.isEmpty()) {
            throw ApiException.notFound("Prompt resource not found");
        }
        return rows.get(0);
    }

    /** 通过 Outbox 异步追加 Prompt 审计，避免审计域故障回滚已提交的发布事实。 */
    private void appendAudit(CallContext context, String action, String resourceId,
                             Map<String, Object> detail) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("action", action);
        payload.put("resourceType", "PROMPT");
        payload.put("resourceId", resourceId);
        payload.put("detail", detail);
        payload.put("source", "enterprise-agent-core");
        payload.put("userId", context.userId());
        outbox.append(DomainEvent.of("audit.record.requested.v1", resourceId,
                context.tenantId(), payload));
    }

    /** 空值安全文本转换。 */
    private String text(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    /** 将数据库数值转换为 double，空评分按零处理。 */
    private double decimal(Object value) {
        return value instanceof Number number ? number.doubleValue() : 0D;
    }

    /** 将数据库数值转换为 long。 */
    private long number(Object value) {
        return value instanceof Number number ? number.longValue() : 0L;
    }
}
