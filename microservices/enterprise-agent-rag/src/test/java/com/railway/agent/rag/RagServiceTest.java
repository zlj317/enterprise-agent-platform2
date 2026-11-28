package com.railway.agent.rag;

import com.railway.agent.contract.ApiException;
import com.railway.agent.contract.CallContext;
import com.railway.agent.rag.client.RagSidecarClient;
import com.railway.agent.rag.repository.RagRepository;
import com.railway.agent.rag.service.RagService;
import com.railway.agent.rag.service.impl.RagServiceImpl;
import com.railway.agent.rag.vo.RagDebugVO;
import com.railway.agent.rag.vo.RagRetrieveVO;
import com.railway.agent.rag.vo.RetrievalResultVO;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** RAG 领域集成测试；使用独立 H2 演示库验证引用、租户隔离和密级控制。 */
@SpringBootTest(classes = RagServiceApplication.class, webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        properties = {"spring.application.name=enterprise-agent-rag", "spring.profiles.active=demo"})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RagServiceTest {
    /** 被测检索领域服务。 */
    @Autowired
    private RagService rag;
    /** 用于构造受控测试知识和核对数据库状态的 JDBC 模板。 */
    @Autowired
    private JdbcTemplate jdbc;

    /** 每个用例前删除测试知识，避免私有和机密用例相互污染。 */
    @BeforeEach
    void resetTestKnowledge() {
        // 必须先删切片和文档，再删知识集，保持测试数据的外键依赖顺序。
        jdbc.update("DELETE FROM kb_chunk WHERE chunk_id BETWEEN 990001 AND 990099");
        jdbc.update("DELETE FROM kb_document WHERE doc_id BETWEEN 990001 AND 990099");
        jdbc.update("DELETE FROM kb_dataset WHERE dataset_id BETWEEN 990001 AND 990099");
    }

    /** 验证运行检索返回带连续编号的上下文和同序号引用。 */
    @Test
    void retrieveBuildsNumberedCitations() {
        // 使用演示库真实受电弓知识，Top-K 为两条且关闭侧车以验证本地排序。
        RetrievalResultVO result = rag.retrieve(context(1001, true), new RagRetrieveVO(
                "10001", "受电弓无法升弓，应该检查哪些安全条件和部件？", 2, false));

        // 上下文必须包含前两个编号，引用数量与 Top-K 一致。
        assertTrue(result.context().contains("[1]"));
        assertTrue(result.context().contains("[2]"));
        assertEquals(2, result.citations().size());
        // 引用编号从一开始连续排列，文档名和页码均已归一化。
        assertEquals(1, result.citations().get(0).index());
        assertEquals(2, result.citations().get(1).index());
        assertFalse(result.citations().get(0).document().isBlank());
        assertTrue(result.citations().get(0).page() >= 1);
        // 模型上下文中的文档来源必须与引用对象一致。
        assertTrue(result.context().contains(result.citations().get(0).document()));
    }

    /** 验证其他租户即使知道知识集 ID 也无法读取切片。 */
    @Test
    void crossTenantCannotReadDataset() {
        // 租户 1002 请求租户 1001 的知识集，SQL 租户条件应返回空证据。
        RetrievalResultVO result = rag.retrieve(context(1002, true), new RagRetrieveVO(
                "10001", "受电弓升弓前必须做什么", 5, false));

        assertEquals("", result.context());
        assertTrue(result.citations().isEmpty());
    }

    /** 验证普通用户排除机密和组织私有知识，知识库管理员可访问。 */
    @Test
    void confidentialAndOrganizationKnowledgeRequireManager() {
        // 构造租户内机密文档，普通用户即使知识集本身为 TENANT 也不可检索。
        insertKnowledge(990001L, "TENANT", "CONFIDENTIAL", "机密受电弓联锁测试内容");
        RagRetrieveVO confidential = new RagRetrieveVO("990001", "受电弓联锁", 5, false);
        assertTrue(rag.retrieve(context(1001, false), confidential).citations().isEmpty());
        // 知识库管理员拥有 kb:manage，可以读取同租户已审核机密文档。
        assertEquals(1, rag.retrieve(context(1001, true), confidential).citations().size());

        // 构造组织私有但非机密文档，验证 visibility=ORG 的独立访问控制。
        insertKnowledge(990002L, "ORG", "INTERNAL", "组织私有制动风源测试内容");
        RagRetrieveVO organization = new RagRetrieveVO("990002", "制动风源", 5, false);
        assertTrue(rag.retrieve(context(1001, false), organization).citations().isEmpty());
        assertEquals(1, rag.retrieve(context(1001, true), organization).citations().size());
    }

    /** 验证调试权限和真实候选指标，空知识集只扩展为当前身份可见知识。 */
    @Test
    void debugRequiresPermissionAndReportsMeasuredMetrics() {
        // 没有调试权限的普通身份不能查看切片正文和评分。
        CallContext withoutDebug = new CallContext(4001, 1001, "user", "User", List.of("USER"),
                List.of("chat:use"), "rag-debug-denied", "zh-CN", null);
        assertThrows(ApiException.class, () -> rag.debug(withoutDebug,
                new RagRetrieveVO("", "受电弓", 5, false)));

        // 有调试权限但非知识库管理员时，空知识集只包含 TENANT 可见知识集。
        RagDebugVO debug = rag.debug(context(1001, false), new RagRetrieveVO("", "受电弓", 5, false));
        assertFalse(debug.candidates().isEmpty());
        assertFalse(debug.results().isEmpty());
        // 指标来自本次实际候选和结果，不包含伪造的固定召回率。
        assertEquals(1, debug.metrics().get("datasetCount"));
        assertEquals(debug.candidates().size(), debug.metrics().get("candidateCount"));
        assertEquals(debug.results().size(), debug.metrics().get("resultCount"));
        assertEquals(false, debug.metrics().get("sidecarEnabled"));
        assertEquals(false, debug.metrics().get("reranked"));
    }

    /** 验证 rerank=false 不会调用边车，显式 true 才进入可选重排分支。 */
    @Test
    void rerankFlagControlsOptionalSidecarInvocation() {
        // 使用 mock 仓库构造一条已授权候选，避免测试依赖演示数据细节。
        RagRepository repository = mock(RagRepository.class);
        RagSidecarClient sidecar = mock(RagSidecarClient.class);
        when(repository.chunks(eq(1001L), eq(List.of(990001L)), eq(true))).thenReturn(List.of(Map.of(
                "chunk_id", 990001L, "doc_id", 990001L, "dataset_id", 990001L,
                "file_name", "rerank-test.txt", "content", "受电弓升弓前必须验电",
                "page_no", 1, "section", "安全联锁", "data_level", "INTERNAL")));
        // 边车配置开启才能验证请求开关本身，而不是被配置关闭短路。
        when(sidecar.isEnabled()).thenReturn(true);
        when(sidecar.rerank(any(CallContext.class), anyString(), anyList(), anyInt()))
                .thenReturn(Map.of(0, 0.91D));
        RagService service = new RagServiceImpl(repository, sidecar);
        CallContext context = context(1001, true);

        // 公开调试搜索显式关闭重排时，领域服务不得访问边车。
        service.retrieve(context, new RagRetrieveVO("990001", "受电弓", 1, false));
        verifyNoInteractions(sidecar);

        // Agent 内部检索显式开启时，边车收到同一问题、候选列表和有界 Top-N。
        service.retrieve(context, new RagRetrieveVO("990001", "受电弓", 1, true));
        verify(sidecar).isEnabled();
        verify(sidecar).rerank(eq(context), eq("受电弓"), anyList(), eq(2));
    }

    /** 验证非法知识集 ID 返回受控参数错误。 */
    @Test
    void invalidDatasetIdIsRejected() {
        assertThrows(ApiException.class, () -> rag.retrieve(context(1001, false),
                new RagRetrieveVO("10001,not-a-number", "受电弓", 5, false)));
    }

    /**
     * 构造一套租户内已审核测试知识。
     *
     * @param baseId 数据集、文档和切片共用的测试 ID 前缀
     * @param visibility 知识集可见性
     * @param dataLevel 文档密级
     * @param content 检索正文
     */
    private void insertKnowledge(long baseId, String visibility, String dataLevel, String content) {
        // 只插入必填列，其余字段使用演示表默认值。
        jdbc.update("""
                INSERT INTO kb_dataset(dataset_id,tenant_id,dataset_code,name,visibility)
                VALUES(?,1001,?,?,?)
                """, baseId, "RAG_TEST_" + baseId, "RAG 测试知识集 " + baseId, visibility);
        // 文档必须为 READY 且 APPROVED，否则无法进入检索候选。
        jdbc.update("""
                INSERT INTO kb_document(doc_id,tenant_id,dataset_id,file_name,parse_status,data_level,review_status,hash_md5)
                VALUES(?,1001,?,?,'READY',?,'APPROVED',?)
                """, baseId, baseId, "rag-test-" + baseId + ".txt", dataLevel, "rag-test-hash-" + baseId);
        // 切片状态和删除标记使用默认有效值，正文直接作为可控测试证据。
        jdbc.update("""
                INSERT INTO kb_chunk(chunk_id,tenant_id,doc_id,dataset_id,content,page_no,section)
                VALUES(?,1001,?,?,?,1,'测试章节')
                """, baseId, baseId, baseId, content);
    }

    /**
     * 创建指定租户和权限的调用上下文。
     *
     * @param tenantId 租户 ID
     * @param privileged 是否拥有知识库管理权限
     * @return 不可变调用上下文
     */
    private CallContext context(long tenantId, boolean privileged) {
        // 普通调试身份仍拥有检索调试权限，但看不到 ORG 或 CONFIDENTIAL 内容。
        List<String> permissions = privileged
                ? List.of("chat:use", "kb:search:debug", "kb:manage")
                : List.of("chat:use", "kb:search:debug");
        return new CallContext(4001, tenantId, "tester", "Tester", List.of("USER"), permissions,
                "rag-test-" + tenantId, "zh-CN", null);
    }
}
