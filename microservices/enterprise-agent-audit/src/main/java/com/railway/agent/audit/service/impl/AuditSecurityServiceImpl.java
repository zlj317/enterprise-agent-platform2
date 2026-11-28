package com.railway.agent.audit.service.impl;

import com.railway.agent.audit.repository.AuditSecurityRepository;
import com.railway.agent.audit.service.AuditSecurityService;
import com.railway.agent.audit.vo.AuditLogVO;
import com.railway.agent.audit.vo.AuditPageVO;
import com.railway.agent.audit.vo.AuditRecordVO;
import com.railway.agent.audit.vo.RiskDecisionVO;
import com.railway.agent.audit.vo.RiskInspectVO;
import com.railway.agent.audit.vo.RiskRuleTestVO;
import com.railway.agent.common.AccessControl;
import com.railway.agent.common.IdempotencyService;
import com.railway.agent.common.JsonNumbers;
import com.railway.agent.common.MaskingUtil;
import com.railway.agent.contract.ApiException;
import com.railway.agent.contract.CallContext;
import com.railway.agent.contract.IdGenerator;
import com.railway.agent.contract.PageResult;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/** 风控与审计业务实现；强动作优先，审计链在租户行锁内追加。 */
@Service
@Transactional(readOnly = true)
public class AuditSecurityServiceImpl implements AuditSecurityService {
    /** 审计时间格式，与单体版持久化契约保持一致。 */
    private static final DateTimeFormatter AUDIT_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");
    /** 数据仓库。 */
    private final AuditSecurityRepository repository;
    /** JSON 序列化器。 */
    private final ObjectMapper mapper;
    /** 治理写操作的持久化幂等组件。 */
    private final IdempotencyService idempotency;

    /** 注入仓库、序列化器和幂等组件。 */
    public AuditSecurityServiceImpl(AuditSecurityRepository repository, ObjectMapper mapper,
                                    IdempotencyService idempotency) {
        this.repository = repository;
        this.mapper = mapper;
        this.idempotency = idempotency;
    }

    /** 按优先级检查全部规则，命中动作强度最高者决定最终放行结果。 */
    @Override
    @Transactional
    public RiskDecisionVO inspect(CallContext context, RiskInspectVO request) {
        AccessControl.requireTenant(context);
        if (request == null || request.stage() == null
                || !("INPUT".equalsIgnoreCase(request.stage()) || "OUTPUT".equalsIgnoreCase(request.stage()))) {
            throw ApiException.badRequest("Risk stage must be INPUT or OUTPUT");
        }
        String content = request.content() == null ? "" : request.content();
        if (content.isBlank()) {
            return new RiskDecisionVO("PASS", false, content);
        }
        String direction = request.stage().toUpperCase(Locale.ROOT);
        String selectedAction = "PASS";
        String selectedReplacement = content;
        for (Map<String, Object> rule : repository.riskRules(context.tenantId(), direction)) {
            String pattern = String.valueOf(rule.get("pattern"));
            Pattern compiled = compile(pattern);
            var matcher = compiled.matcher(content);
            if (!matcher.find()) {
                continue;
            }
            String action = String.valueOf(rule.get("action"));
            String replacement = "REPLACE".equals(action)
                    ? MaskingUtil.mask(matcher.replaceAll("[内容已脱敏]")) : content;
            if (priority(action) > priority(selectedAction)) {
                selectedAction = action;
                selectedReplacement = replacement;
            }
            long ruleId = number(rule.get("rule_id"));
            repository.incrementRiskHit(ruleId);
            String snippet = content.substring(0, Math.min(content.length(), 300));
            repository.insertRiskHit(context.tenantId(), ruleId, request.runId(), context.userId(),
                    direction, MaskingUtil.mask(snippet), action);
        }
        return new RiskDecisionVO(selectedAction, "BLOCK".equals(selectedAction), selectedReplacement);
    }

    /** 测试规则，不修改命中计数或历史。 */
    @Override
    public Map<String, Object> testRule(CallContext context, RiskRuleTestVO request) {
        AccessControl.require(context, "risk:rule:manage");
        String content = request.content() == null ? "" : request.content();
        try {
            boolean matched = Pattern.compile(request.pattern(), Pattern.CASE_INSENSITIVE).matcher(content).find();
            String action = matched ? request.action() : "PASS";
            String output = matched && "REPLACE".equals(action) ? MaskingUtil.mask(content) : content;
            return Map.of("matched", matched, "action", action, "output", output);
        } catch (Exception ex) {
            throw ApiException.badRequest("Invalid regular expression");
        }
    }

    /** 在租户行锁内计算并追加哈希链记录。 */
    @Override
    @Transactional
    public long record(CallContext context, AuditRecordVO request) {
        AccessControl.requireTenant(context);
        repository.lockTenant(context.tenantId());
        String previous = repository.latestAuditHash(context.tenantId());
        long logId = IdGenerator.next();
        LocalDateTime now = LocalDateTime.now().truncatedTo(ChronoUnit.MILLIS);
        String detail = MaskingUtil.mask(mapper.writeValueAsString(request.detail() == null ? Map.of() : request.detail()));
        String source = request.source() == null || request.source().isBlank() ? "service" : request.source();
        String payload = previous + "|" + context.tenantId() + "|" + context.userId() + "|" + request.action()
                + "|" + request.resourceType() + "|" + request.resourceId() + "|" + detail + "|" + AUDIT_TIME.format(now);
        String hash = sha256(payload);
        repository.insertAudit(logId, context.tenantId(), context.userId(), request.action(), request.resourceType(),
                request.resourceId(), detail, source, previous, hash, now);
        return logId;
    }

    /** 返回有界分页审计。 */
    @Override
    public AuditPageVO page(CallContext context, String action, Long userId, String resourceType, int page, int size) {
        AccessControl.require(context, "audit:log:query");
        int safePage = Math.max(1, page);
        int safeSize = Math.min(500, Math.max(1, size));
        long total = repository.auditCount(context.tenantId(), action, userId, resourceType);
        List<AuditLogVO> records = repository.auditPage(context.tenantId(), action, userId, resourceType,
                safePage, safeSize).stream().map(this::toVO).toList();
        return new AuditPageVO(records, total, safePage, safeSize);
    }

    /** 按插入顺序重算哈希链并返回首个断裂点。 */
    @Override
    public Map<String, Object> verify(CallContext context) {
        AccessControl.require(context, "audit:log:query");
        String previous = "0".repeat(64);
        int checked = 0;
        for (Map<String, Object> row : repository.auditRows(context.tenantId())) {
            String payload = previous + "|" + row.get("tenant_id") + "|" + row.get("user_id") + "|"
                    + row.get("action") + "|" + row.get("resource_type") + "|" + row.get("resource_id")
                    + "|" + row.get("detail") + "|" + auditTime(row.get("create_time"));
            String expected = sha256(payload);
            if (!expected.equals(row.get("cur_hash")) || !previous.equals(row.get("prev_hash"))) {
                return Map.of("valid", false, "checked", checked, "failedLogId", row.get("log_id"),
                        "message", "Hash chain mismatch detected");
            }
            previous = expected;
            checked++;
        }
        return Map.of("valid", true, "checked", checked, "message", "All audit records are intact");
    }

    /** 导出最多五万条审计，并追加导出操作自身。 */
    @Override
    @Transactional
    public String export(CallContext context) {
        AccessControl.require(context, "audit:log:export");
        List<Map<String, Object>> rows = repository.auditRows(context.tenantId()).stream().limit(50000).toList();
        StringBuilder csv = new StringBuilder("log_id,user_id,action,resource_type,resource_id,source,ip,create_time,prev_hash,cur_hash\r\n");
        for (Map<String, Object> row : rows) {
            csv.append(csv(row.get("log_id"))).append(',').append(csv(row.get("user_id"))).append(',')
                    .append(csv(row.get("action"))).append(',').append(csv(row.get("resource_type"))).append(',')
                    .append(csv(row.get("resource_id"))).append(',').append(csv(row.get("source"))).append(',')
                    .append(csv(row.get("ip"))).append(',').append(csv(row.get("create_time"))).append(',')
                    .append(csv(row.get("prev_hash"))).append(',').append(csv(row.get("cur_hash"))).append("\r\n");
        }
        String watermark = "AUDIT-" + context.tenantId() + "-" + System.currentTimeMillis();
        String fileName = "audit-" + LocalDate.now() + ".csv";
        repository.insertExportLog(context.tenantId(), context.userId(), watermark, fileName);
        record(context, new AuditRecordVO("AUDIT_EXPORT", "AUDIT", watermark, Map.of("rows", rows.size()), "web"));
        return csv.toString();
    }

    /** 直接投影数据库审计行，保留单体治理页的 snake_case 字段和全部分页元数据。 */
    @Override
    public PageResult<Map<String, Object>> compatibleAuditPage(CallContext context, String action, Long userId,
                                                               String resourceType, int page, int size) {
        AccessControl.requireTenant(context);
        AccessControl.require(context, "audit:log:query");
        int safePage = Math.max(1, page);
        int safeSize = Math.min(500, Math.max(1, size));
        List<Map<String, Object>> rows = repository.auditPage(context.tenantId(), action, userId, resourceType,
                safePage, safeSize).stream().map(row -> {
            // 有序投影明确兼容字段，避免安全域 VO 的 camelCase 泄漏到治理页。
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("log_id", row.get("log_id"));
            item.put("create_time", row.get("create_time"));
            item.put("user_id", row.get("user_id"));
            item.put("action", row.get("action"));
            item.put("resource_type", row.get("resource_type"));
            item.put("resource_id", row.get("resource_id"));
            item.put("detail", row.get("detail"));
            item.put("source", row.get("source"));
            item.put("ip", row.get("ip"));
            item.put("prev_hash", row.get("prev_hash"));
            item.put("cur_hash", row.get("cur_hash"));
            return item;
        }).toList();
        return new PageResult<>(rows, repository.auditCount(context.tenantId(), action, userId, resourceType),
                safePage, safeSize);
    }

    /** 只读汇总合规与灾备状态；调度域再次校验报表权限后才能跨域披露。 */
    @Override
    public Map<String, Object> governanceSummary(CallContext context) {
        AccessControl.requireTenant(context);
        AccessControl.require(context, "report:view");
        return Map.of("compliance", repository.complianceSummary(context.tenantId()),
                "disasterRecovery", repository.disasterRecoverySummary(context.tenantId()));
    }

    /** 幂等执行模拟演练；计划行与审计链在同一独立事务内提交。 */
    @Override
    @Transactional
    public Map<String, Object> drill(CallContext context, long planId, String idempotencyKey) {
        AccessControl.requireTenant(context);
        AccessControl.require(context, "dr:manage");
        requireKey(idempotencyKey);
        return idempotency.execute("governance-dr-drill", idempotencyKey, planId, () -> {
            // 与审计链采用相同的租户锁顺序，降低多实例并发死锁概率。
            repository.lockTenant(context.tenantId());
            Map<String, Object> plan = repository.lockDrPlan(context.tenantId(), planId);
            if (plan == null) {
                throw ApiException.notFound("Disaster recovery plan not found");
            }
            LocalDateTime now = LocalDateTime.now().truncatedTo(ChronoUnit.MILLIS);
            if (repository.markDrilled(context.tenantId(), planId, now) != 1) {
                throw ApiException.conflict("Disaster recovery plan changed during drill");
            }
            record(context, new AuditRecordVO("DR_DRILL", "DR_PLAN", String.valueOf(planId),
                    Map.of("result", "PASSED", "mode", "SIMULATION"), "web"));
            return repository.lockDrPlan(context.tenantId(), planId);
        });
    }

    /** 治理风控测试沿用单体幂等要求，重复请求不重复执行规则。 */
    @Override
    public Map<String, Object> testGovernanceRule(CallContext context, RiskRuleTestVO request, String idempotencyKey) {
        AccessControl.requireTenant(context);
        AccessControl.require(context, "risk:rule:manage");
        requireKey(idempotencyKey);
        if (request == null) {
            throw ApiException.badRequest("Risk rule test request is required");
        }
        return idempotency.execute("governance-risk-test", idempotencyKey, request,
                () -> testRule(context, request));
    }

    /** 治理写接口拒绝空幂等键，避免无保护重复执行。 */
    private void requireKey(String key) {
        if (key == null || key.isBlank()) {
            throw ApiException.badRequest("Idempotency-Key is required");
        }
    }

    /** 无效正则降级为字面量备选模式，避免错误规则拖垮在线请求。 */
    private Pattern compile(String pattern) {
        try {
            return Pattern.compile(pattern, Pattern.CASE_INSENSITIVE);
        } catch (Exception ex) {
            String fallback = Arrays.stream(pattern.split("\\|")).map(Pattern::quote)
                    .reduce((left, right) -> left + "|" + right).orElse("(?!)");
            return Pattern.compile(fallback, Pattern.CASE_INSENSITIVE);
        }
    }

    /** 动作强度：BLOCK 高于 REPLACE，高于 WARN。 */
    private int priority(String action) {
        return switch (action) {
            case "BLOCK" -> 3;
            case "REPLACE" -> 2;
            case "WARN" -> 1;
            default -> 0;
        };
    }

    /** 将数据库行转换为审计 VO。 */
    private AuditLogVO toVO(Map<String, Object> row) {
        return new AuditLogVO(number(row.get("log_id")), number(row.get("user_id")), text(row.get("action")),
                text(row.get("resource_type")), text(row.get("resource_id")), text(row.get("detail")),
                text(row.get("source")), text(row.get("ip")), text(row.get("prev_hash")),
                text(row.get("cur_hash")), time(row.get("create_time")));
    }

    /** CSV 字段统一加引号并转义内部引号。 */
    private String csv(Object value) {
        return "\"" + (value == null ? "" : String.valueOf(value)).replace("\"", "\"\"") + "\"";
    }

    /** 计算 UTF-8 SHA-256 小写十六进制摘要。 */
    private String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    /** 将 JDBC 时间规范为审计契约格式。 */
    private String auditTime(Object value) {
        return AUDIT_TIME.format(time(value));
    }

    /** 兼容 LocalDateTime 和 JDBC Timestamp。 */
    private LocalDateTime time(Object value) {
        if (value instanceof LocalDateTime dateTime) {
            return dateTime;
        }
        if (value instanceof java.sql.Timestamp timestamp) {
            return timestamp.toLocalDateTime();
        }
        return LocalDateTime.parse(String.valueOf(value).replace('T', ' '));
    }

    /** 空值安全长整数转换，并兼容安全 Long 和幂等 JSON 字符串。 */
    private long number(Object value) {
        return JsonNumbers.longValue(value);
    }

    /** 空值安全字符串转换。 */
    private String text(Object value) {
        return value == null ? null : String.valueOf(value);
    }
}
