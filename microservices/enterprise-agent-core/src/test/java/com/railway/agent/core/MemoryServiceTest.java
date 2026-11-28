package com.railway.agent.core;

import com.railway.agent.common.JsonNumbers;
import com.railway.agent.contract.ApiException;
import com.railway.agent.contract.CallContext;
import com.railway.agent.contract.CallContextHolder;
import com.railway.agent.contract.PageResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/** Agent Core 记忆兼容集成测试；覆盖用户隔离、过期过滤、管理员范围和持久化幂等。 */
@SpringBootTest(classes = {AgentCoreApplication.class, MemoryServiceTest.TestConfig.class},
        webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        properties = {
                "spring.application.name=enterprise-agent-core-memory-test",
                "spring.profiles.active=demo",
                "spring.main.allow-bean-definition-overriding=true",
                "app.service.peer-urls="
        })
class MemoryServiceTest {
    /** 被测记忆领域服务。 */
    @Autowired
    private MemoryService memory;
    /** 被测兼容控制器，用于验证幂等写入。 */
    @Autowired
    private MemoryController controller;
    /** 测试数据库。 */
    @Autowired
    private JdbcTemplate jdbc;
    /** 具备记忆管理和用户管理权限的测试身份。 */
    private final CallContext admin = new CallContext(4001, 1001, "memory-admin", "Memory Admin",
            List.of("ADMIN"), List.of("memory:view", "memory:clear", "sys:user:manage"),
            "memory-admin-test", "zh-CN", null);
    /** 仅能查看自己记忆的自助身份。 */
    private final CallContext viewer = new CallContext(4001, 1001, "memory-viewer", "Memory Viewer",
            List.of("USER"), List.of("memory:view"), "memory-viewer-test", "zh-CN", null);
    /** 可管理自己记忆但不能管理其他用户的身份。 */
    private final CallContext selfManager = new CallContext(4001, 1001, "memory-self", "Memory Self",
            List.of("USER"), List.of("memory:view", "memory:clear"), "memory-self-test", "zh-CN", null);

    /** 清理测试记忆、幂等记录和审计事件，并恢复管理员上下文。 */
    @BeforeEach
    void reset() {
        jdbc.update("DELETE FROM agt_memory WHERE tenant_id=1001");
        jdbc.update("DELETE FROM agt_memory WHERE memory_id BETWEEN 990501 AND 990599");
        jdbc.update("DELETE FROM ms_request_dedup WHERE request_key LIKE '4001:%' OR request_key LIKE '4002:%'");
        jdbc.update("DELETE FROM ms_outbox_event WHERE event_type='audit.record.requested.v1' " +
                "AND (payload LIKE '%\"userId\":4001%' OR payload LIKE '%\"userId\":4002%')");
        CallContextHolder.set(admin);
    }

    /** 清除线程身份，避免测试上下文污染同一线程上的后续测试。 */
    @AfterEach
    void clearContext() {
        CallContextHolder.clear();
    }

    /** 新建、汇总、分页、召回、更新和删除均保持兼容，并且写操作幂等。 */
    @Test
    void supportsCompatibleMemoryLifecycleAndIdempotency() {
        MemoryController.CreateRequest create = new MemoryController.CreateRequest(8001L,
                "preference", "受电弓升弓前需要验电", 2D, null);
        Map<String, Object> first = controller.create(admin, create, "memory-create-compat").data();
        Map<String, Object> repeated = controller.create(admin, create, "memory-create-compat").data();
        long memoryId = JsonNumbers.longValue(first.get("memory_id"));
        assertEquals(memoryId, JsonNumbers.longValue(repeated.get("memory_id")));
        assertEquals("PREFERENCE", first.get("memory_type"));
        assertEquals(1D, ((Number) first.get("importance")).doubleValue());
        assertEquals(1L, jdbc.queryForObject("SELECT COUNT(*) FROM agt_memory WHERE memory_id=?",
                Long.class, memoryId));

        Map<String, Object> summary = memory.summary(admin);
        assertEquals(1L, ((Number) summary.get("total")).longValue());
        assertEquals(1, ((List<?>) summary.get("byType")).size());
        PageResult<Map<String, Object>> page = memory.page(admin, 8001L, "PREFERENCE", 1, 20);
        assertEquals(1L, page.total());
        assertEquals(memoryId, ((Number) page.records().get(0).get("memory_id")).longValue());
        List<Map<String, Object>> search = memory.search(admin, "受电弓升弓前需要验电", 8001L, 5);
        assertEquals(1, search.size());
        assertEquals(1D, ((Number) search.get(0).get("score")).doubleValue());

        MemoryController.UpdateRequest update = new MemoryController.UpdateRequest(8001L,
                "FACT", "受电弓升弓前已经完成验电", null);
        Map<String, Object> updated = controller.update(admin, memoryId, update, "memory-update-compat").data();
        controller.update(admin, memoryId, update, "memory-update-compat");
        assertEquals("受电弓升弓前已经完成验电", updated.get("content"));
        assertEquals(1D, ((Number) updated.get("importance")).doubleValue());
        assertEquals(1L, auditCount("MEMORY_CREATE"));
        assertEquals(1L, auditCount("MEMORY_UPDATE"));

        controller.delete(admin, memoryId, "memory-delete-compat");
        controller.delete(admin, memoryId, "memory-delete-compat");
        assertEquals(1, jdbc.queryForObject("SELECT del_flag FROM agt_memory WHERE memory_id=?",
                Integer.class, memoryId));
        assertEquals(1L, auditCount("MEMORY_DELETE"));
    }

    /** 自助用户只看到自己的活跃记忆，管理员分页才扩展到租户内其他用户。 */
    @Test
    void enforcesUserScopeAndExpiryRules() {
        insertMemory(990501L, 4001L, 8001L, "FACT", "自己的活跃记忆", null);
        insertMemory(990502L, 4001L, 8002L, "PROFILE", "自己的过期记忆", LocalDateTime.now().minusDays(1));
        insertMemory(990503L, 4002L, 8001L, "FACT", "其他用户记忆", null);

        PageResult<Map<String, Object>> selfPage = memory.page(viewer, null, null, 1, 20);
        assertEquals(1L, selfPage.total());
        assertEquals(990501L, ((Number) selfPage.records().get(0).get("memory_id")).longValue());
        Map<String, Object> summary = memory.summary(viewer);
        // 总量沿用单体版口径包含过期记录，类型分布只统计活跃记忆。
        assertEquals(2L, ((Number) summary.get("total")).longValue());
        assertEquals(1, ((List<?>) summary.get("byType")).size());
        assertEquals(1, memory.search(viewer, "记忆", null, 5).size());
        assertTrue(memory.search(viewer, "记忆", null, 5).stream()
                .allMatch(row -> ((Number) row.get("user_id")).longValue() == 4001L));

        PageResult<Map<String, Object>> adminPage = memory.page(admin, null, null, 1, 20);
        assertEquals(2L, adminPage.total());
        assertTrue(adminPage.records().stream().anyMatch(row ->
                ((Number) row.get("user_id")).longValue() == 4002L));

        ApiException deniedUpdate = assertThrows(ApiException.class,
                () -> memory.update(selfManager, 990503L, 8001L, "FACT", "越权更新", 0.5D));
        ApiException deniedDelete = assertThrows(ApiException.class,
                () -> memory.delete(selfManager, 990503L));
        assertEquals(404, deniedUpdate.getCode());
        assertEquals(404, deniedDelete.getCode());
        assertEquals("管理员已更新", memory.update(admin, 990503L, 8001L, "FACT", "管理员已更新", 0.5D).get("content"));
    }

    /** 清空只影响当前用户和给定应用范围，幂等重试不会重复计数或扩大范围。 */
    @Test
    void clearsOnlyCurrentUserAndApplicationScope() {
        insertMemory(990511L, 4001L, 8001L, "FACT", "应用记忆", null);
        insertMemory(990512L, 4001L, null, "PROFILE", "全局记忆", null);
        insertMemory(990513L, 4001L, 8002L, "FACT", "其他应用记忆", null);
        insertMemory(990514L, 4002L, 8001L, "FACT", "其他用户应用记忆", null);

        Map<String, Object> first = controller.clear(admin, 8001L, "memory-clear-compat").data();
        Map<String, Object> repeated = controller.clear(admin, 8001L, "memory-clear-compat").data();

        assertEquals(2, ((Number) first.get("cleared")).intValue());
        assertEquals(2, ((Number) repeated.get("cleared")).intValue());
        assertEquals(1, jdbc.queryForObject("SELECT del_flag FROM agt_memory WHERE memory_id=990511", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT del_flag FROM agt_memory WHERE memory_id=990512", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT del_flag FROM agt_memory WHERE memory_id=990513", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT del_flag FROM agt_memory WHERE memory_id=990514", Integer.class));
        assertEquals(1L, auditCount("MEMORY_CLEAR"));
    }

    /** 非法正文、查询、重要度、缺失幂等键和权限都返回稳定客户端错误。 */
    @Test
    void rejectsInvalidMemoryRequests() {
        CallContext denied = new CallContext(4003, 1001, "denied", "Denied", List.of("USER"),
                List.of(), "memory-denied-test", "zh-CN", null);
        MemoryController.CreateRequest blank = new MemoryController.CreateRequest(null,
                "FACT", "   ", 0.5D, null);
        MemoryController.CreateRequest nan = new MemoryController.CreateRequest(null,
                "FACT", "合法正文", Double.NaN, null);

        ApiException missingKey = assertThrows(ApiException.class,
                () -> controller.create(admin, blank, ""));
        ApiException blankContent = assertThrows(ApiException.class,
                () -> controller.create(admin, blank, "memory-blank"));
        ApiException blankQuery = assertThrows(ApiException.class,
                () -> memory.search(admin, " ", null, 5));
        ApiException invalidImportance = assertThrows(ApiException.class,
                () -> controller.create(admin, nan, "memory-nan"));
        ApiException forbidden = assertThrows(ApiException.class, () -> memory.summary(denied));

        assertEquals(400, missingKey.getCode());
        assertEquals(400, blankContent.getCode());
        assertEquals(400, blankQuery.getCode());
        assertEquals(400, invalidImportance.getCode());
        assertEquals(403, forbidden.getCode());
        assertFalse(jdbc.queryForObject("SELECT COUNT(*) FROM agt_memory WHERE create_by=4001",
                Long.class) > 0);
    }

    /** 插入一条记忆测试事实，过期时间为空表示永久有效。 */
    private void insertMemory(long id, long userId, Long appId, String type, String content,
                              LocalDateTime expireTime) {
        jdbc.update("""
                INSERT INTO agt_memory(memory_id,tenant_id,user_id,app_id,memory_type,content,vector_id,
                    importance,source_run_id,hit_count,last_hit_time,expire_time,status,create_time,update_time,
                    create_by,del_flag)
                VALUES(?,1001,?,?,?,?,?,0.5,NULL,0,NULL,?,1,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,?,0)
                """, id, userId, appId, type, content, "mem_" + id, expireTime, userId);
    }

    /** 统计当前测试用户产生的指定记忆审计事件。 */
    private long auditCount(String action) {
        Long count = jdbc.queryForObject("SELECT COUNT(*) FROM ms_outbox_event " +
                        "WHERE event_type='audit.record.requested.v1' AND payload LIKE ? AND payload LIKE ?",
                Long.class, "%\"userId\":4001%", "%\"" + action + "\"%");
        return count == null ? 0L : count;
    }

    /** 模拟 Agent 运行时，记忆测试不触发跨域模型或 RAG 调用。 */
    @TestConfiguration(proxyBeanMethods = false)
    static class TestConfig {
        /** 提供运行时替身，保持应用上下文完整且完全本地化。 */
        @Bean
        @Primary
        AgentRuntimeService mockRuntime() {
            return mock(AgentRuntimeService.class);
        }
    }
}
