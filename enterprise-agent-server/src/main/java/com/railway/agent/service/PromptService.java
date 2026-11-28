package com.railway.agent.service;

import com.railway.agent.common.ApiException;
import com.railway.agent.security.AuthUser;
import com.railway.agent.security.PermissionService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 提示词编译、发布、A/B 实验结论和可复用片段服务。
 * 编译过程保持租户隔离，绝不将变量作为代码执行，只进行文本替换。
 */
@Service
public class PromptService {
    /** 读取提示词模板、版本、实验和片段。 */
    private final JdbcTemplate jdbc;
    /** 将提示词编写操作限制给提示词管理员。 */
    private final PermissionService permissions;

    /** 注入持久化和授权依赖。 */
    public PromptService(JdbcTemplate jdbc, PermissionService permissions) {
        this.jdbc = jdbc;
        this.permissions = permissions;
    }

    /**
     * 渲染草稿、版本或模板，并报告缺失的占位符。
     * 内容优先级依次为草稿正文、versionId、templateId。
     */
    public Map<String, Object> compile(AuthUser user, Long templateId, Long versionId, Map<String, Object> variables, String draftContent) {
        permissions.require(user, "prompt:manage");
        String content;
        if (draftContent != null && !draftContent.isBlank()) {
            // 未保存的编辑器修改优先使用，且不会触碰持久化版本。
            content = draftContent;
        } else if (versionId != null) {
            content = String.valueOf(jdbc.queryForMap("SELECT content FROM agt_prompt_version WHERE version_id=? AND tenant_id=? AND del_flag=0",
                    versionId, user.tenantId()).get("content"));
        } else if (templateId != null) {
            content = String.valueOf(jdbc.queryForMap("SELECT content FROM agt_prompt_template WHERE template_id=? AND tenant_id=? AND del_flag=0",
                    templateId, user.tenantId()).get("content"));
        } else {
            throw ApiException.badRequest("templateId or versionId is required");
        }
        Map<String, Object> values = variables == null ? Map.of() : variables;
        // 占位符名允许字母、数字、下划线、点和连字符，以支持嵌套业务键。
        Matcher matcher = Pattern.compile("\\{\\{\\s*([\\w.-]+)\\s*}}").matcher(content);
        Set<String> required = new LinkedHashSet<>();
        StringBuilder rendered = new StringBuilder();
        while (matcher.find()) {
            String name = matcher.group(1);
            required.add(name);
            Object value = values.get(name);
            // quoteReplacement 避免变量值中的美元符号或反斜杠破坏替换结果。
            matcher.appendReplacement(rendered, Matcher.quoteReplacement(value == null ? "{{" + name + "}}" : String.valueOf(value)));
        }
        matcher.appendTail(rendered);
        List<String> missing = required.stream().filter(name -> values.get(name) == null).toList();
        // 按首次出现顺序返回必需变量，便于编辑器生成稳定的检查清单。
        return Map.of("content", rendered.toString(), "variables", required, "missingVariables", missing,
                "tokenEstimate", Math.max(1, rendered.length() / 2), "ready", missing.isEmpty());
    }

    /** 发布一个租户所有的提示词版本，并记录变更说明和 Token 估算值。 */
    public Map<String, Object> publishVersion(AuthUser user, long versionId, String changeNote) {
        permissions.require(user, "prompt:manage");
        Map<String, Object> version = jdbc.queryForMap("SELECT * FROM agt_prompt_version WHERE version_id=? AND tenant_id=? AND del_flag=0",
                versionId, user.tenantId());
        LocalDateTime now = LocalDateTime.now();
        // 调用方未提供新说明时，COALESCE 保留已有变更说明。
        jdbc.update("UPDATE agt_prompt_version SET state='PUBLISHED',published_time=?,change_note=COALESCE(?,change_note),token_estimate=?,update_time=? WHERE version_id=?",
                now, changeNote, Math.max(1, String.valueOf(version.get("content")).length() / 2), now, versionId);
        return jdbc.queryForMap("SELECT * FROM agt_prompt_version WHERE version_id=? AND tenant_id=?", versionId, user.tenantId());
    }

    /** 结束 A/B 实验，并根据已持久化汇总评分选择 A、B 或 DRAW。 */
    public Map<String, Object> concludeExperiment(AuthUser user, long experimentId) {
        permissions.require(user, "prompt:manage");
        Map<String, Object> experiment = jdbc.queryForMap("SELECT * FROM agt_prompt_abtest WHERE experiment_id=? AND tenant_id=? AND del_flag=0",
                experimentId, user.tenantId());
        double scoreA = ((Number) experiment.getOrDefault("variant_a_score", 0)).doubleValue();
        double scoreB = ((Number) experiment.getOrDefault("variant_b_score", 0)).doubleValue();
        String winner = scoreA == scoreB ? "DRAW" : scoreA > scoreB ? "A" : "B";
        jdbc.update("UPDATE agt_prompt_abtest SET state='ENDED',winner=?,end_time=?,update_time=? WHERE experiment_id=?",
                winner, LocalDateTime.now(), LocalDateTime.now(), experimentId);
        return jdbc.queryForMap("SELECT * FROM agt_prompt_abtest WHERE experiment_id=? AND tenant_id=?", experimentId, user.tenantId());
    }

    /** 列出租户所有的提示词片段，可按片段类型过滤。 */
    public List<Map<String, Object>> fragments(AuthUser user, String type) {
        permissions.require(user, "prompt:manage");
        if (type == null || type.isBlank()) {
            return jdbc.queryForList("SELECT * FROM agt_prompt_fragment WHERE tenant_id=? AND del_flag=0 ORDER BY fragment_code", user.tenantId());
        }
        return jdbc.queryForList("SELECT * FROM agt_prompt_fragment WHERE tenant_id=? AND fragment_type=? AND del_flag=0 ORDER BY fragment_code",
                user.tenantId(), type);
    }

    /** 对片段执行字面量替换，并增加其使用计数。 */
    public Map<String, Object> renderFragment(AuthUser user, long fragmentId, Map<String, Object> variables) {
        permissions.require(user, "prompt:manage");
        Map<String, Object> fragment = jdbc.queryForMap("SELECT * FROM agt_prompt_fragment WHERE fragment_id=? AND tenant_id=? AND del_flag=0",
                fragmentId, user.tenantId());
        String content = String.valueOf(fragment.get("content"));
        for (var entry : (variables == null ? Map.<String, Object>of() : variables).entrySet()) {
            // 片段使用精确的 {{name}} 替换，不编译正则表达式。
            content = content.replace("{{" + entry.getKey() + "}}", String.valueOf(entry.getValue()));
        }
        jdbc.update("UPDATE agt_prompt_fragment SET usage_count=usage_count+1 WHERE fragment_id=?", fragmentId);
        return Map.of("fragmentId", fragmentId, "content", content);
    }
}
