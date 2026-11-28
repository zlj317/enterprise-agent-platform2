package com.railway.agent.quota.service.impl;

import com.railway.agent.common.AccessControl;
import com.railway.agent.common.IdempotencyService;
import com.railway.agent.common.InternalServiceClient;
import com.railway.agent.common.JsonNumbers;
import com.railway.agent.common.event.OutboxRepository;
import com.railway.agent.contract.ApiException;
import com.railway.agent.contract.CallContext;
import com.railway.agent.contract.DomainEvent;
import com.railway.agent.quota.repository.QuotaRepository;
import com.railway.agent.quota.service.QuotaService;
import com.railway.agent.quota.vo.QuotaReleaseVO;
import com.railway.agent.quota.vo.QuotaReservationVO;
import com.railway.agent.quota.vo.QuotaReserveVO;
import com.railway.agent.quota.vo.QuotaSettlementResultVO;
import com.railway.agent.quota.vo.QuotaSettlementVO;
import com.railway.agent.quota.vo.QuotaSnapshotVO;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 配额业务实现；事务、状态流转、权限和 Outbox 均在本层集中处理。 */
@Service
@Transactional(readOnly = true)
public class QuotaServiceImpl implements QuotaService {
    /** 预占的合法状态集合。 */
    private static final Set<String> RESERVATION_STATES = Set.of("RESERVED", "REJECTED", "SETTLED", "RELEASED");
    /** 配额持久化仓库。 */
    private final QuotaRepository repository;
    /** 与业务事务同库的领域事件仓库。 */
    private final OutboxRepository outbox;
    /** 模型用量域的签名内部调用客户端。 */
    private final InternalServiceClient internal;
    /** 月度账单生成的持久化幂等服务。 */
    private final IdempotencyService idempotency;

    /** 注入领域仓库、Outbox、内部用量查询和幂等依赖。 */
    public QuotaServiceImpl(QuotaRepository repository, OutboxRepository outbox,
                            InternalServiceClient internal, IdempotencyService idempotency) {
        this.repository = repository;
        this.outbox = outbox;
        this.internal = internal;
        this.idempotency = idempotency;
    }

    /** 锁定租户配额后完成预算、QPS 和并发判断，拒绝结果也持久化以保证幂等。 */
    @Override
    @Transactional
    public QuotaReservationVO reserve(CallContext context, QuotaReserveVO request) {
        AccessControl.requireTenant(context);
        if (request == null || request.appId() == null || request.runId() == null || request.estimatedTokens() <= 0) {
            throw ApiException.badRequest("Invalid quota reservation request");
        }
        if (!repository.publishedAppExists(context.tenantId(), request.appId())) {
            throw ApiException.notFound("Published Agent application not found");
        }
        Map<String, Object> quota = repository.tenantQuota(context.tenantId(), true);
        if (quota == null) {
            throw ApiException.quota("Tenant quota is not configured");
        }
        // 月度上限在首次预占和幂等重试中必须保持相同语义。
        long limit = number(quota, "monthly_token_limit");
        Map<String, Object> existing = repository.findReservation(context.tenantId(), request.runId());
        if (existing != null) {
            return reservationResult(existing, limit);
        }
        long projected = number(quota, "used_tokens") + repository.reservedTokens(context.tenantId())
                + request.estimatedTokens();
        long active = repository.activeReservations(context.tenantId());
        long recent = repository.recentReservations(context.tenantId(), LocalDateTime.now().minusSeconds(1));
        String reason = null;
        if (projected > limit) {
            reason = "MONTHLY_TOKEN_LIMIT";
        } else if (active >= number(quota, "concurrent_run_limit")) {
            reason = "CONCURRENT_RUN_LIMIT";
        } else if (recent >= number(quota, "qps_limit")) {
            reason = "QPS_LIMIT";
        }
        boolean accepted = reason == null;
        long reservationId = repository.insertReservation(context.tenantId(), request.appId(), request.runId(),
                context.userId(), request.estimatedTokens(), accepted ? "RESERVED" : "REJECTED", reason,
                LocalDateTime.now());
        return new QuotaReservationVO(reservationId, accepted, limit);
    }

    /** 结算只允许 RESERVED 到 SETTLED；重复结算返回首次实际用量而不重复计数。 */
    @Override
    @Transactional
    public QuotaSettlementResultVO settle(CallContext context, QuotaSettlementVO request) {
        AccessControl.requireTenant(context);
        if (request == null || request.reservationId() == null || request.runId() == null
                || request.modelCode() == null || request.modelCode().isBlank()
                || request.promptTokens() < 0 || request.completionTokens() < 0
                || request.costAmount() < 0 || !Double.isFinite(request.costAmount())) {
            throw ApiException.badRequest("Invalid quota settlement request");
        }
        Map<String, Object> reservation = ownedReservation(context, request.reservationId(), request.runId());
        String state = text(reservation.get("state"));
        if ("SETTLED".equals(state)) {
            return settlementResult(reservation, true);
        }
        if (!"RESERVED".equals(state)) {
            throw ApiException.conflict("Only a reserved quota can be settled");
        }
        if (repository.tenantQuota(context.tenantId(), true) == null) {
            throw ApiException.quota("Tenant quota is not configured");
        }
        LocalDateTime now = LocalDateTime.now();
        int updated = repository.markSettled(context.tenantId(), request.reservationId(), request.modelCode(),
                request.promptTokens(), request.completionTokens(), request.costAmount(), now);
        if (updated == 0) {
            throw ApiException.conflict("Quota reservation state changed during settlement");
        }
        long totalTokens = (long) request.promptTokens() + request.completionTokens();
        repository.incrementUsage(context.tenantId(), totalTokens);
        repository.upsertBill(context.tenantId(), number(reservation, "app_id"), request.modelCode(),
                request.promptTokens(), request.completionTokens(), request.costAmount(), now);
        outbox.append(DomainEvent.of("quota.settled.v1", String.valueOf(request.reservationId()),
                context.tenantId(), Map.of("reservationId", request.reservationId(), "runId", request.runId(),
                "appId", number(reservation, "app_id"), "modelCode", request.modelCode(),
                "totalTokens", totalTokens, "costAmount", request.costAmount())));
        return new QuotaSettlementResultVO(request.reservationId(), "SETTLED", totalTokens,
                request.costAmount(), false);
    }

    /** 释放不扣减实际用量；已结算预占保持终态并返回幂等成功。 */
    @Override
    @Transactional
    public QuotaSettlementResultVO release(CallContext context, QuotaReleaseVO request) {
        AccessControl.requireTenant(context);
        if (request == null || request.reservationId() == null || request.runId() == null) {
            throw ApiException.badRequest("Invalid quota release request");
        }
        Map<String, Object> reservation = ownedReservation(context, request.reservationId(), request.runId());
        String state = text(reservation.get("state"));
        if ("SETTLED".equals(state) || "RELEASED".equals(state)) {
            return settlementResult(reservation, true);
        }
        if (!"RESERVED".equals(state)) {
            throw ApiException.conflict("Only a reserved quota can be released");
        }
        String reason = request.reason() == null ? "RUN_ABORTED" : request.reason();
        int updated = repository.markReleased(context.tenantId(), request.reservationId(), reason, LocalDateTime.now());
        if (updated == 0) {
            throw ApiException.conflict("Quota reservation state changed during release");
        }
        outbox.append(DomainEvent.of("quota.released.v1", String.valueOf(request.reservationId()),
                context.tenantId(), Map.of("reservationId", request.reservationId(), "runId", request.runId(),
                "appId", number(reservation, "app_id"), "reason", reason)));
        return new QuotaSettlementResultVO(request.reservationId(), "RELEASED", 0, 0, false);
    }

    /** 管理端读取配额前显式校验查看权限。 */
    @Override
    public QuotaSnapshotVO snapshot(CallContext context) {
        AccessControl.require(context, "quota:view");
        Map<String, Object> quota = repository.tenantQuota(context.tenantId(), false);
        if (quota == null) {
            throw ApiException.notFound("Tenant quota not found");
        }
        return new QuotaSnapshotVO(context.tenantId(), number(quota, "monthly_token_limit"),
                number(quota, "used_tokens"), repository.reservedTokens(context.tenantId()),
                (int) number(quota, "qps_limit"), (int) number(quota, "concurrent_run_limit"),
                repository.activeReservations(context.tenantId()), text(quota.get("exceed_policy")),
                repository.scopes(context.tenantId()));
    }

    /** 月份必须使用 YYYY-MM，避免把任意字符串带入报表查询。 */
    @Override
    public List<Map<String, Object>> bills(CallContext context, String month) {
        AccessControl.require(context, "quota:view");
        if (month != null && !month.matches("\\d{4}-\\d{2}")) {
            throw ApiException.badRequest("Bill month must use YYYY-MM format");
        }
        return repository.bills(context.tenantId(), month);
    }

    /** 幂等重算月度账单；先读取有界用量，再在租户行锁内确定性覆盖账单。 */
    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public Map<String, Object> generateBills(CallContext context, String month, String idempotencyKey) {
        AccessControl.requireTenant(context);
        AccessControl.require(context, "budget:manage");
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw ApiException.badRequest("Idempotency-Key is required");
        }
        String targetMonth = normalizeBillMonth(month);
        // 内部 HTTP 查询放在业务事务之外，避免远端抖动长时间持有账单行锁。
        List<BillGroup> groups = readBillingGroups(targetMonth);
        return idempotency.execute("governance-bill-generate", idempotencyKey, Map.of("month", targetMonth),
                () -> replaceMonthlyBills(context, targetMonth, groups));
    }

    /** 将模型域分组映射为账单事实，并合并演示库遗留的同自然键重复账单。 */
    private Map<String, Object> replaceMonthlyBills(CallContext context, String month, List<BillGroup> groups) {
        if (repository.lockTenant(context.tenantId()) == null) {
            throw ApiException.notFound("Tenant not found");
        }
        LocalDateTime now = LocalDateTime.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        Map<BillKey, Long> canonicalBills = new HashMap<>();
        int retired = 0;
        // 同一自然键保留最小账单 ID，其余历史重复项软删除，避免报表叠加旧数据。
        for (Map<String, Object> bill : repository.activeBillsForMonth(context.tenantId(), month)) {
            BillKey key = new BillKey(number(bill, "app_id"), text(bill.get("model_code")));
            Long previous = canonicalBills.putIfAbsent(key, number(bill, "bill_id"));
            if (previous != null) {
                requireUpdated(repository.softDeleteBill(context.tenantId(), number(bill, "bill_id"), now),
                        "Historical duplicate bill changed during generation");
                retired++;
            }
        }
        Set<BillKey> matched = new HashSet<>();
        for (BillGroup group : groups) {
            BillKey key = group.key();
            matched.add(key);
            Long billId = canonicalBills.get(key);
            if (billId == null) {
                repository.insertBill(context.tenantId(), group.appId(), group.modelCode(), month,
                        group.promptTokens(), group.completionTokens(), group.amount(), context.userId(), now);
            } else {
                requireUpdated(repository.replaceBill(context.tenantId(), billId, group.promptTokens(),
                        group.completionTokens(), group.amount(), now), "Bill changed during generation");
            }
        }
        // 已没有用量事实的自然键也退出当前账单列表，但底层记录仍可追溯。
        for (Map.Entry<BillKey, Long> bill : canonicalBills.entrySet()) {
            if (!matched.contains(bill.getKey())) {
                requireUpdated(repository.softDeleteBill(context.tenantId(), bill.getValue(), now),
                        "Stale bill changed during generation");
                retired++;
            }
        }
        Map<String, Object> result = Map.of("month", month, "generated", groups.size(),
                "mode", "DETERMINISTIC");
        // 账单变更和审计事件同事务提交，消息消费者可据此刷新聚合投影。
        outbox.append(DomainEvent.of("quota.bill_generated.v1", month, context.tenantId(),
                Map.of("action", "BILL_GENERATE", "month", month, "generated", groups.size(),
                        "retired", retired, "mode", "DETERMINISTIC")));
        return result;
    }

    /** 严格校验 YYYY-MM，并拒绝格式正确但实际不存在的月份。 */
    private String normalizeBillMonth(String month) {
        String target = month == null || month.isBlank() ? YearMonth.now().toString() : month.trim();
        if (!target.matches("\\d{4}-\\d{2}")) {
            throw ApiException.badRequest("Bill month must use YYYY-MM format");
        }
        try {
            YearMonth.parse(target);
        } catch (java.time.format.DateTimeParseException ex) {
            throw ApiException.badRequest("Bill month must use YYYY-MM format");
        }
        return target;
    }

    /** 读取并校验模型域账单分组，限制批次大小且拒绝重复自然键。 */
    private List<BillGroup> readBillingGroups(String month) {
        Map[] rows = internal.get("enterprise-agent-llm", "/internal/model/usage/bills?month=" + month, Map[].class);
        if (rows == null) {
            // 空列表代表真实零用量，null 代表下游契约损坏，绝不能据此删除整月账单。
            throw new ApiException(503, "Billing usage projection is unavailable",
                    "INTERNAL_ERROR", "DEPENDENCY_UNAVAILABLE");
        }
        if (rows.length > 5000) {
            throw ApiException.badRequest("Billing group batch is too large");
        }
        Map<BillKey, BillGroup> groups = new java.util.LinkedHashMap<>();
        for (Map<?, ?> row : rows) {
            if (row == null) {
                throw ApiException.badRequest("Invalid billing group from model service");
            }
            long appId = JsonNumbers.longValue(row.get("app_id"), -1);
            long promptTokens = JsonNumbers.longValue(row.get("prompt_tokens"), -1);
            long completionTokens = JsonNumbers.longValue(row.get("completion_tokens"), -1);
            String modelCode = text(row.get("model_code"));
            if (appId <= 0 || promptTokens < 0 || completionTokens < 0 || modelCode.isBlank()
                    || modelCode.length() > 128) {
                throw ApiException.badRequest("Invalid billing group from model service");
            }
            BigDecimal amount = decimalValue(row.get("amount"));
            BillGroup group = new BillGroup(appId, modelCode, promptTokens, completionTokens, amount);
            if (groups.putIfAbsent(group.key(), group) != null) {
                throw ApiException.conflict("Model service returned duplicate billing groups");
            }
        }
        return List.copyOf(groups.values());
    }

    /** 将动态 JSON 金额转换为非负、有限且符合账单列精度的十进制数。 */
    private BigDecimal decimalValue(Object value) {
        try {
            BigDecimal amount = new BigDecimal(String.valueOf(value)).setScale(4, RoundingMode.HALF_UP);
            if (amount.signum() < 0 || amount.precision() - amount.scale() > 14) {
                throw new NumberFormatException("Invalid billing amount");
            }
            return amount;
        } catch (NumberFormatException | ArithmeticException ex) {
            throw ApiException.badRequest("Invalid billing amount from model service");
        }
    }

    /** 条件更新未命中说明账单被并发修改，必须回滚而不是静默继续。 */
    private void requireUpdated(int updated, String message) {
        if (updated != 1) {
            throw ApiException.conflict(message);
        }
    }

    /** 返回当前租户预占历史，不暴露其他企业运行。 */
    @Override
    public List<Map<String, Object>> reservations(CallContext context) {
        AccessControl.require(context, "quota:view");
        return repository.reservations(context.tenantId());
    }

    /** 校验预占归属和运行号，防止跨租户或跨运行结算。 */
    private Map<String, Object> ownedReservation(CallContext context, long reservationId, long runId) {
        Map<String, Object> reservation = repository.lockReservation(context.tenantId(), reservationId);
        if (reservation == null || number(reservation, "run_id") != runId
                || !RESERVATION_STATES.contains(text(reservation.get("state")))) {
            throw ApiException.notFound("Quota reservation not found");
        }
        return reservation;
    }

    /** 将持久化预占转换为 Agent Core 需要的三字段回执，并保持真实月度上限。 */
    private QuotaReservationVO reservationResult(Map<String, Object> reservation, long tokenLimit) {
        return new QuotaReservationVO(number(reservation, "reservation_id"),
                !"REJECTED".equals(text(reservation.get("state"))), tokenLimit);
    }

    /** 将持久化终态转换为统一结算结果。 */
    private QuotaSettlementResultVO settlementResult(Map<String, Object> reservation, boolean idempotentHit) {
        return new QuotaSettlementResultVO(number(reservation, "reservation_id"), text(reservation.get("state")),
                number(reservation, "prompt_tokens") + number(reservation, "completion_tokens"),
                decimal(reservation, "cost_amount"), idempotentHit);
    }

    /** 账单自然键；仅应用和模型决定当前月份的规范账单。 */
    private record BillKey(long appId, String modelCode) {
    }

    /** 模型域返回的单个账单分组，金额保留十进制精度。 */
    private record BillGroup(long appId, String modelCode, long promptTokens, long completionTokens,
                             BigDecimal amount) {
        /** 返回用于合并历史账单的自然键。 */
        BillKey key() {
            return new BillKey(appId, modelCode);
        }
    }

    /** 空值安全地将数据库列转换为长整数。 */
    private long number(Map<String, Object> row, String key) {
        Object value = row.get(key);
        return JsonNumbers.longValue(value);
    }

    /** 空值安全地将数据库列转换为字符串。 */
    private String text(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    /** 空值安全地将 DECIMAL 成本转换为双精度响应值。 */
    private double decimal(Map<String, Object> row, String key) {
        Object value = row.get(key);
        return value instanceof Number number ? number.doubleValue() : 0;
    }
}
