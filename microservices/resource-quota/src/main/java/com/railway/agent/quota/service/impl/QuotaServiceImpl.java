package com.railway.agent.quota.service.impl;

import com.railway.agent.common.AccessControl;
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
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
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

    /** 注入领域仓库和 Outbox。 */
    public QuotaServiceImpl(QuotaRepository repository, OutboxRepository outbox) {
        this.repository = repository;
        this.outbox = outbox;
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
        Map<String, Object> existing = repository.findReservation(context.tenantId(), request.runId());
        if (existing != null) {
            return reservationResult(existing);
        }
        long limit = number(quota, "monthly_token_limit");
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

    /** 将持久化预占转换为 Agent Core 需要的三字段回执。 */
    private QuotaReservationVO reservationResult(Map<String, Object> reservation) {
        return new QuotaReservationVO(number(reservation, "reservation_id"),
                !"REJECTED".equals(text(reservation.get("state"))), number(reservation, "estimated_tokens"));
    }

    /** 将持久化终态转换为统一结算结果。 */
    private QuotaSettlementResultVO settlementResult(Map<String, Object> reservation, boolean idempotentHit) {
        return new QuotaSettlementResultVO(number(reservation, "reservation_id"), text(reservation.get("state")),
                number(reservation, "prompt_tokens") + number(reservation, "completion_tokens"),
                decimal(reservation, "cost_amount"), idempotentHit);
    }

    /** 空值安全地将数据库列转换为长整数。 */
    private long number(Map<String, Object> row, String key) {
        Object value = row.get(key);
        return value instanceof Number number ? number.longValue() : 0;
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
