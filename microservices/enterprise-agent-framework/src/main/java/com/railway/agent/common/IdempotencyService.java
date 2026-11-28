package com.railway.agent.common;

import com.railway.agent.contract.ApiException;
import com.railway.agent.contract.CallContextHolder;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.function.Supplier;

/** 数据库持久化幂等；同一用户、同一操作和同一幂等键只生效一次。 */
@Service
public class IdempotencyService {
    /** JDBC 模板。 */
    private final JdbcTemplate jdbc;
    /** 事务模板。 */
    private final TransactionTemplate transactions;
    /** JSON 序列化器。 */
    private final ObjectMapper mapper;

    /** 注入数据库、事务和序列化依赖。 */
    public IdempotencyService(JdbcTemplate jdbc, TransactionTemplate transactions, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.transactions = transactions;
        this.mapper = mapper;
    }

    /** 首次调用执行副作用并保存响应；重试返回首次结果，参数不同则返回 409。 */
    public Map<String, Object> execute(String operation, String key, Object request,
                                       Supplier<Map<String, Object>> action) {
        String requestKey = CallContextHolder.current().userId() + ":" + operation + ":" + key;
        String hash = hash(request);
        TransactionTemplate isolated = new TransactionTemplate(transactions.getTransactionManager());
        isolated.setPropagationBehavior(Propagation.REQUIRES_NEW.value());
        // 先独立提交占位行，后续业务事务不再持有幂等键锁。
        Object claimed = isolated.execute(status -> {
            Map<String, Object> existing = find(requestKey);
            if (existing != null) {
                if (!hash.equals(existing.get("request_hash"))) {
                    throw ApiException.conflict("Idempotency key was reused with different parameters");
                }
                if (!"COMPLETED".equals(existing.get("state"))) {
                    throw ApiException.conflict("The original request is still being processed");
                }
                return readResponse(existing.get("response_json"));
            }
            try {
                jdbc.update("""
                        INSERT INTO ms_request_dedup(request_key,request_hash,state,create_time,expire_time)
                        VALUES(?,?,'PROCESSING',?,?)
                        """, requestKey, hash, LocalDateTime.now(), LocalDateTime.now().plusHours(24));
                return Boolean.TRUE;
            } catch (DuplicateKeyException duplicate) {
                throw ApiException.conflict("Duplicate request is being processed");
            }
        });
        if (!Boolean.TRUE.equals(claimed)) {
            return (Map<String, Object>) claimed;
        }
        try {
            // 副作用和完成响应在同一独立事务提交，调用方回滚不会留下半完成幂等记录。
            return isolated.execute(status -> {
                Map<String, Object> result = action.get();
                String response = writeResponse(result);
                jdbc.update("UPDATE ms_request_dedup SET response_json=?,state='COMPLETED' WHERE request_key=?",
                        response, requestKey);
                return result;
            });
        } catch (RuntimeException | Error ex) {
            try {
                // 已确认失败后释放占位，允许同一幂等键安全重试。
                isolated.executeWithoutResult(status ->
                        jdbc.update("DELETE FROM ms_request_dedup WHERE request_key=? AND state='PROCESSING'", requestKey));
            } catch (RuntimeException cleanupFailure) {
                // 清理失败不能遮蔽原始业务异常，占位记录仍会在到期后自动失效。
            }
            throw ex;
        }
    }

    /** 在幂等动作已提交后补充最终响应；仅允许更新当前用户和操作的已完成记录。 */
    public void updateResponse(String operation, String key, Map<String, Object> response) {
        if (key == null || key.isBlank()) {
            throw ApiException.badRequest("Idempotency key is required");
        }
        String requestKey = CallContextHolder.current().userId() + ":" + operation + ":" + key;
        int updated = jdbc.update("UPDATE ms_request_dedup SET response_json=? WHERE request_key=? AND state='COMPLETED'",
                writeResponse(response), requestKey);
        if (updated != 1) {
            throw ApiException.conflict("Idempotent response is not available for completion");
        }
    }

    /** 查询未过期幂等记录。 */
    private Map<String, Object> find(String requestKey) {
        return jdbc.queryForList("SELECT * FROM ms_request_dedup WHERE request_key=? AND expire_time>?",
                        requestKey, LocalDateTime.now())
                .stream().findFirst().orElse(null);
    }

    /** 对规范化请求 JSON 计算 SHA-256，避免保存原始敏感请求。 */
    private String hash(Object request) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(mapper.writeValueAsBytes(request));
            StringBuilder result = new StringBuilder();
            for (byte value : digest) {
                result.append(String.format("%02x", value));
            }
            return result.toString();
        } catch (Exception ex) {
            throw new IllegalStateException("Unable to hash idempotent request", ex);
        }
    }

    /** 序列化首次执行响应。 */
    private String writeResponse(Map<String, Object> response) {
        try {
            return mapper.writeValueAsString(response);
        } catch (Exception ex) {
            throw new IllegalStateException("Unable to store idempotent response", ex);
        }
    }

    /** 反序列化重试响应。 */
    @SuppressWarnings("unchecked")
    private Map<String, Object> readResponse(Object response) {
        try {
            return mapper.readValue(String.valueOf(response), Map.class);
        } catch (Exception ex) {
            throw new IllegalStateException("Stored idempotent response is invalid", ex);
        }
    }
}
