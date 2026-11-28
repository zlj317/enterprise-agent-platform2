package com.railway.agent.common;

import com.railway.agent.contract.ApiException;
import com.railway.agent.contract.CallContext;
import com.railway.agent.contract.CallContextHolder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.math.BigDecimal;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 内部资源摘要回归测试；验证租户隔离、数值聚合、脱敏和列名注入防护。 */
class ResourceCrudServiceTest {
    /** 当前测试租户的只读调用上下文。 */
    private final CallContext context = new CallContext(4001, 1001, "tester", "Tester", List.of("USER"),
            List.of(), "resource-crud-test", "zh-CN", null);
    /** 被测通用资源服务。 */
    private ResourceCrudService resources;
    /** 用于准备测试事实的 JDBC 模板。 */
    private JdbcTemplate jdbc;

    /** 为每个用例创建独立内存库和最小资源表。 */
    @BeforeEach
    void setUp() {
        // 随机库名避免 H2 的 DB_CLOSE_DELAY 让不同用例共享同名表。
        DriverManagerDataSource dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:resource-crud-" + UUID.randomUUID()
                        + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("""
                CREATE TABLE test_resource(
                    item_id BIGINT PRIMARY KEY,
                    tenant_id BIGINT NOT NULL,
                    name VARCHAR(128),
                    status INT NOT NULL DEFAULT 0,
                    amount DECIMAL(18,2) NOT NULL DEFAULT 0,
                    password VARCHAR(128),
                    create_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    del_flag INT NOT NULL DEFAULT 0
                )
                """);
        ResourceCatalog catalog = new ResourceCatalog().register("items", "test_resource", "item_id", false);
        resources = new ResourceCrudService(new NamedParameterJdbcTemplate(jdbc), catalog);
        CallContextHolder.set(context);
    }

    /** 每个用例后清除线程身份，避免污染同一线程上的其他测试。 */
    @AfterEach
    void clearContext() {
        CallContextHolder.clear();
    }

    /** 计数与合计只包含当前租户未删除记录，并支持状态过滤。 */
    @Test
    void summarizesCountsAndSumsWithinTenant() {
        insert(1L, 1001L, "甲", 1, "10.50", false);
        insert(2L, 1001L, "乙", 1, "20.00", false);
        insert(3L, 1001L, "丙", 0, "5.00", false);
        insert(4L, 1002L, "其他租户", 1, "100.00", false);
        insert(5L, 1001L, "已删除", 1, "99.00", true);

        Map<String, Object> all = resources.summarize("items", null, null, List.of("amount"));
        Map<String, Object> enabled = resources.summarize("items", "status", 1, List.of("amount"));
        Map<String, Object> disabled = resources.summarize("items", "status", 0, List.of());

        assertEquals(3L, ((Number) all.get("count")).longValue());
        assertEquals(0, new BigDecimal(String.valueOf(sums(all).get("amount"))).compareTo(new BigDecimal("35.50")));
        assertEquals(2L, ((Number) enabled.get("count")).longValue());
        assertEquals(0, new BigDecimal(String.valueOf(sums(enabled).get("amount"))).compareTo(new BigDecimal("30.50")));
        assertEquals(1L, ((Number) disabled.get("count")).longValue());
        assertTrue(sums(disabled).isEmpty());
    }

    /** 首条记录按主键稳定返回，并遮蔽密码等敏感字段。 */
    @Test
    void returnsFirstSanitizedRecordFromCurrentTenant() {
        insert(1L, 1002L, "其他租户", 1, "100.00", false);
        insert(2L, 1001L, "当前租户", 1, "20.00", false);
        insert(3L, 1001L, "较新记录", 1, "30.00", false);

        Map<String, Object> first = resources.findFirst("items", "status", 1);

        assertEquals(2L, ((Number) first.get("item_id")).longValue());
        assertEquals("当前租户", first.get("name"));
        assertEquals("********", first.get("password"));
        assertTrue(resources.findFirst("items", "name", "不存在").isEmpty());
    }

    /** 过滤值始终参数化，包含 SQL 片段的字符串只会按普通文本比较。 */
    @Test
    void bindsFilterValuesInsteadOfConcatenatingSql() {
        insert(1L, 1001L, "甲", 1, "10.00", false);
        insert(2L, 1001L, "乙", 1, "20.00", false);

        Map<String, Object> result = resources.summarize("items", "name", "甲' OR '1'='1", List.of());

        assertEquals(0L, ((Number) result.get("count")).longValue());
    }

    /** 敏感列、不存在列、空白列和超量合计列均返回受控 400。 */
    @Test
    void rejectsUnsafeSummaryColumns() {
        insert(1L, 1001L, "甲", 1, "10.00", false);

        assertEquals(400, assertThrows(ApiException.class,
                () -> resources.summarize("items", "password", "secret", List.of())).getCode());
        assertEquals(400, assertThrows(ApiException.class,
                () -> resources.summarize("items", null, null, List.of("password"))).getCode());
        assertEquals(400, assertThrows(ApiException.class,
                () -> resources.summarize("items", "missing_column", 1, List.of())).getCode());
        assertEquals(400, assertThrows(ApiException.class,
                () -> resources.summarize("items", "status) OR 1=1 --", 1, List.of())).getCode());
        assertEquals(400, assertThrows(ApiException.class,
                () -> resources.summarize("items", null, null, Collections.singletonList(null))).getCode());
        assertEquals(400, assertThrows(ApiException.class,
                () -> resources.summarize("items", null, null, Collections.nCopies(11, "amount"))).getCode());
    }

    /** 插入一条最小测试记录，密码固定用于验证输出脱敏。 */
    private void insert(long id, long tenantId, String name, int status, String amount, boolean deleted) {
        jdbc.update("""
                INSERT INTO test_resource(item_id,tenant_id,name,status,amount,password,del_flag)
                VALUES(?,?,?,?,?,?,?)
                """, id, tenantId, name, status, new BigDecimal(amount), "plain-secret", deleted ? 1 : 0);
    }

    /** 从统一摘要结构中读取合计 Map。 */
    private Map<?, ?> sums(Map<String, Object> summary) {
        return (Map<?, ?>) summary.get("sums");
    }
}
