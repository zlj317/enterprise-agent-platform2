package com.railway.agent.service;

import com.railway.agent.common.ApiException;
import com.railway.agent.common.MaskingUtil;
import com.railway.agent.common.SnowflakeId;
import com.railway.agent.security.AuthUser;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.*;
import java.util.regex.Pattern;

/**
 * 基于规则的输入/输出风险检查。命中规则按优先级执行，
 * 每次命中都会审计，并采用最强动作（BLOCK > REPLACE > WARN）。
 */
@Service
public class RiskService {
    /**
     * 不可变的风险检查结果。
     * @param action PASS、WARN、REPLACE 或 BLOCK。
     * @param replacement 下游可使用的原始内容或脱敏内容。
     * @param ruleId 命中的规则 ID；PASS 时为 null。
     * @param ruleName 命中的规则名称；PASS 时为 null。
     */
    public record Decision(String action, String replacement, Long ruleId, String ruleName) {
        /** 供运行时快速判断是否应阻止生成结果的便捷谓词。 */
        public boolean blocked() { return "BLOCK".equals(action); }
    }

    /** 加载启用中的风险规则，并保存命中计数和历史。 */
    private final JdbcTemplate jdbc;

    /** 注入持久化依赖。 */
    public RiskService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 针对一次运行，按平台和租户规则检查 INPUT 或 OUTPUT 内容。 */
    public Decision inspect(AuthUser user, String direction, String content, Long runId) {
        if (content == null || content.isBlank()) {
            return new Decision("PASS", content, null, null);
        }
        List<Map<String, Object>> rules = jdbc.queryForList("""
                SELECT * FROM agt_risk_rule WHERE del_flag=0 AND status=1 AND rule_type=?
                AND (scope='PLATFORM' OR tenant_id=?) ORDER BY priority
                """, direction, user.tenantId());
        Decision selected = null;
        for (Map<String, Object> rule : rules) {
            String pattern = String.valueOf(rule.get("pattern"));
            Pattern compiled;
            try {
                compiled = Pattern.compile(pattern, Pattern.CASE_INSENSITIVE);
            } catch (Exception ex) {
                // 无效正则降级为以竖线分隔的字面量备选模式。
                compiled = Pattern.compile(Arrays.stream(pattern.split("\\|")).map(Pattern::quote).reduce((a, b) -> a + "|" + b).orElse("(?!)"), Pattern.CASE_INSENSITIVE);
            }
            var matcher = compiled.matcher(content);
            if (!matcher.find()) {
                continue;
            }
            String action = String.valueOf(rule.get("action"));
            String replacement = "REPLACE".equals(action) ? MaskingUtil.mask(matcher.replaceAll("[内容已脱敏]")) : content;
            Decision candidate = new Decision(action, replacement, ((Number) rule.get("rule_id")).longValue(), String.valueOf(rule.get("rule_name")));
            if (selected == null || priority(action) > priority(selected.action())) {
                // 多条规则命中同一内容时保留动作强度最高的结果。
                selected = candidate;
            }
            jdbc.update("UPDATE agt_risk_rule SET hit_count=hit_count+1 WHERE rule_id=?", rule.get("rule_id"));
            // 仅持久化脱敏片段，避免审计历史重复保存敏感内容。
            jdbc.update("INSERT INTO agt_risk_hit(hit_id,tenant_id,rule_id,run_id,user_id,direction,content_snippet,action,create_time,update_time,create_by,del_flag) VALUES(?,?,?,?,?,?,?,?,?,?,?,0)",
                    SnowflakeId.next(), user.tenantId(), rule.get("rule_id"), runId, user.userId(), direction,
                    MaskingUtil.mask(content.substring(0, Math.min(content.length(), 300))), action, LocalDateTime.now(), LocalDateTime.now(), user.userId());
        }
        return selected == null ? new Decision("PASS", content, null, null) : selected;
    }

    /** 使用示例内容测试草稿规则，但不写入命中历史。 */
    public Map<String, Object> testRule(String pattern, String action, String content) {
        try {
            boolean matched = Pattern.compile(pattern, Pattern.CASE_INSENSITIVE).matcher(content).find();
            return Map.of("matched", matched, "action", matched ? action : "PASS", "output", matched && "REPLACE".equals(action) ? MaskingUtil.mask(content) : content);
        } catch (Exception ex) {
            throw ApiException.badRequest("Invalid regular expression");
        }
    }

    /** 用于选择限制性最强命中动作的数值强度。 */
    private int priority(String action) {
        return switch (action) {
            case "BLOCK" -> 3;
            case "REPLACE" -> 2;
            case "WARN" -> 1;
            default -> 0;
        };
    }
}
