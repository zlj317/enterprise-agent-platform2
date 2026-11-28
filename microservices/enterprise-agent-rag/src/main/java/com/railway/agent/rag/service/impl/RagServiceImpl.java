package com.railway.agent.rag.service.impl;

import com.railway.agent.common.AccessControl;
import com.railway.agent.contract.ApiException;
import com.railway.agent.contract.CallContext;
import com.railway.agent.rag.client.RagSidecarClient;
import com.railway.agent.rag.repository.RagRepository;
import com.railway.agent.rag.service.RagService;
import com.railway.agent.rag.vo.CitationVO;
import com.railway.agent.rag.vo.RagDebugVO;
import com.railway.agent.rag.vo.RagRetrieveVO;
import com.railway.agent.rag.vo.RetrievalResultVO;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * RAG 领域业务实现。
 * 当前基线使用词法评分和轨道交通同义词语义代理，生产环境可在同一候选契约下替换为真实向量检索。
 */
@Service
@Transactional(readOnly = true)
public class RagServiceImpl implements RagService {
    /** 最终返回数量的下限，防止直接领域调用绕过 HTTP 校验。 */
    private static final int MIN_TOP_K = 1;
    /** 最终返回数量的上限，避免一次运行向模型注入过量证据。 */
    private static final int MAX_TOP_K = 20;
    /** 召回候选上限，为侧车重排保留备选同时限制内存和网络载荷。 */
    private static final int MAX_CANDIDATES = 80;
    /** 单次请求最多可指定的知识集数量，避免构造过大的 SQL IN 列表。 */
    private static final int MAX_DATASETS = 50;
    /** 引用摘要最大长度，完整正文只进入有界的模型上下文。 */
    private static final int MAX_SNIPPET = 400;
    /** 本地混合排序：融合分降序，同分时按切片 ID 升序保证稳定。 */
    private static final Comparator<Chunk> FUSED_ORDER = Comparator
            .comparingDouble(Chunk::fusedScore).reversed().thenComparingLong(Chunk::chunkId);
    /** 侧车融合排序：最终分降序，同分时仍按切片 ID 升序。 */
    private static final Comparator<Chunk> FINAL_ORDER = Comparator
            .comparingDouble(Chunk::finalScore).reversed().thenComparingLong(Chunk::chunkId);
    /** 轨道交通演示同义词，仅提升本地语义代理的相关性，不代表真实嵌入模型。 */
    private static final Map<String, List<String>> SYNONYMS = Map.of(
            "受电弓", List.of("升弓", "联锁", "电磁阀", "验电"),
            "制动", List.of("闸瓦", "风源", "制动缸", "不缓解"),
            "车门", List.of("can", "控制器", "门状态"),
            "故障码", List.of("pto", "联锁", "异常"));

    /** 记录可选侧车失败，便于排查但不向用户暴露旁路内部细节。 */
    private static final Logger log = LoggerFactory.getLogger(RagServiceImpl.class);
    /** 负责租户、可见性和密级过滤的数据仓库。 */
    private final RagRepository repository;
    /** 可选 Python 重排旁路，关闭或失败时不影响本地检索。 */
    private final RagSidecarClient sidecar;

    /**
     * 注入检索仓库和可选侧车。
     *
     * @param repository 租户隔离的数据访问层
     * @param sidecar 无状态重排客户端
     */
    public RagServiceImpl(RagRepository repository, RagSidecarClient sidecar) {
        this.repository = repository;
        this.sidecar = sidecar;
    }

    /**
     * 为 Agent 运行检索授权知识并生成编号引用。
     *
     * @param context 已签名的调用上下文
     * @param request 检索条件
     * @return 可直接插入模型提示词的上下文和引用
     */
    @Override
    public RetrievalResultVO retrieve(CallContext context, RagRetrieveVO request) {
        // 内部调用同样验证租户，禁止系统签名头绕过租户隔离。
        AccessControl.requireTenant(context);
        // 运行检索不指定知识集时直接返回空证据，不扩大为租户全库检索。
        SearchResult search = search(context, request, false);
        // 上下文片段和引用使用同一个循环，保证 [n] 编号永远一一对应。
        List<String> contextParts = new ArrayList<>();
        List<CitationVO> citations = new ArrayList<>();
        for (int index = 0; index < search.selected().size(); index++) {
            Chunk chunk = search.selected().get(index);
            int citationIndex = index + 1;
            // 页码缺失时已在候选映射阶段归一化为第一页。
            String section = chunk.section().isBlank() ? "" : "（" + chunk.section() + "）";
            // 编号放在上下文最前面，模型回答中的 [n] 才能准确关联引用。
            contextParts.add("[" + citationIndex + "] " + chunk.document() + " 第" + chunk.page()
                    + "页" + section + "：" + chunk.content());
            // 摘要限制四百字符，完整证据仍保留在受控上下文片段中。
            citations.add(new CitationVO(citationIndex, chunk.document(), chunk.page(),
                    round(chunk.finalScore()), snippet(chunk.content())));
        }
        // 空结果返回空字符串和空列表，避免模型收到 null 占位符。
        return new RetrievalResultVO(String.join("\n\n", contextParts), List.copyOf(citations));
    }

    /**
     * 执行可解释的调试检索。
     *
     * @param context 调用上下文
     * @param request 调试条件
     * @return 召回候选、最终结果和实测指标
     */
    @Override
    public RagDebugVO debug(CallContext context, RagRetrieveVO request) {
        // 调试接口会暴露切片正文和评分，必须再次校验独立按钮权限。
        AccessControl.require(context, "kb:search:debug");
        // 使用纳秒计时，返回真实耗时而不是单体版固定演示指标。
        long started = System.nanoTime();
        // 调试未指定知识集时允许搜索当前身份可见的租户知识集。
        SearchResult search = search(context, request, true);
        // 候选映射保留重排前状态，结果映射展示重排后的最终状态。
        List<Map<String, Object>> candidates = search.candidates().stream()
                .map(chunk -> chunkMap(chunk, false)).toList();
        List<Map<String, Object>> results = search.selected().stream()
                .map(chunk -> chunkMap(chunk, true)).toList();
        // 毫秒耗时经过下限截断，避免极快查询显示为零。
        long latencyMs = Math.max(0L, (System.nanoTime() - started) / 1_000_000L);
        // 所有指标均来自本次实际查询，不伪造召回率或精确率。
        Map<String, Object> metrics = Map.of(
                "datasetCount", search.datasetCount(),
                "candidateCount", candidates.size(),
                "resultCount", results.size(),
                "latencyMs", latencyMs,
                "reranked", search.reranked(),
                "sidecarEnabled", sidecar.isEnabled(),
                "rankingStrategy", "LEXICAL_SEMANTIC_HYBRID");
        return new RagDebugVO(candidates, results, metrics);
    }

    /**
     * 执行租户过滤、候选召回、可选重排和 Top-K 截断。
     *
     * @param context 调用上下文
     * @param request 检索条件
     * @param allowAllDatasets 调试场景是否允许空知识集表示全部可见知识集
     * @return 候选、最终结果和本次实际知识集数量
     */
    private SearchResult search(CallContext context, RagRetrieveVO request, boolean allowAllDatasets) {
        // 领域方法可能被测试或内部代码直接调用，因此不能只依赖控制器注解。
        AccessControl.requireTenant(context);
        if (request == null || request.question() == null || request.question().isBlank()) {
            throw ApiException.badRequest("Question is required");
        }
        // 限制问题长度，避免词元集合和候选评分被恶意超大输入放大。
        String question = request.question().trim();
        if (question.length() > 8000) {
            throw ApiException.badRequest("Question is too long");
        }
        // HTTP 校验之外再次限制 Top-K，保证直接调用也返回有界结果。
        int topK = Math.max(MIN_TOP_K, Math.min(request.topK(), MAX_TOP_K));
        // 只有知识库管理员可以访问组织私有知识集和机密文档。
        boolean privileged = context.hasPermission("kb:manage");
        // 解析应用绑定快照，非法 ID 返回稳定四百错误而不是五百异常。
        List<Long> datasetIds = parseDatasetIds(request.datasetIds());
        // 空列表在调试场景扩展为可见知识集，运行场景保持空证据。
        if (datasetIds.isEmpty() && allowAllDatasets) {
            datasetIds = repository.visibleDatasets(context.tenantId(), privileged);
        }
        if (datasetIds.isEmpty()) {
            return new SearchResult(List.of(), List.of(), false, 0, topK);
        }
        // SQL 同时约束切片、文档和知识集租户，并过滤可见性、密级、审核和解析状态。
        List<Map<String, Object>> rows = repository.chunks(context.tenantId(), datasetIds, privileged);
        // 使用动态数组保留评分后的候选，空正文不会进入模型上下文。
        List<Chunk> scored = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            Chunk chunk = toChunk(question, row);
            if (chunk != null) {
                scored.add(chunk);
            }
        }
        // 初始排序使用七比三的语义代理和词法融合，和生产接口契约保持一致。
        scored.sort(FUSED_ORDER);
        // 召回窗口大于最终 Top-K，为可选重排保留四倍备选并限制最多八十条。
        int recallLimit = Math.min(MAX_CANDIDATES, Math.max(topK, topK * 4));
        List<Chunk> recalled = List.copyOf(scored.subList(0, Math.min(recallLimit, scored.size())));
        // 在重排前复制候选，调试响应可以同时观察初始召回和最终排序。
        List<Chunk> candidates = List.copyOf(recalled);
        boolean reranked = false;
        // 只有显式开启、配置启用且存在候选时才调用可选旁路。
        if (request.rerank() && sidecar.isEnabled() && !recalled.isEmpty()) {
            try {
                List<String> documents = recalled.stream().map(Chunk::content).toList();
                int rerankTopN = Math.min(MAX_TOP_K, Math.max(topK, topK * 2));
                // 侧车只返回索引和分数，Java 根据索引恢复已授权候选元数据。
                Map<Integer, Double> rankings = sidecar.rerank(context, question, documents, rerankTopN);
                if (!rankings.isEmpty()) {
                    List<Chunk> ranked = new ArrayList<>(recalled.size());
                    for (int index = 0; index < recalled.size(); index++) {
                        Double sidecarScore = rankings.get(index);
                        // 未被侧车返回的候选仍保留本地融合分，不会凭空增加侧车分数。
                        ranked.add(sidecarScore == null ? recalled.get(index)
                                : recalled.get(index).withSidecarScore(sidecarScore));
                    }
                    // 最终分由本地融合分和侧车分数共同决定，避免完全信任旁路结果。
                    ranked.sort(FINAL_ORDER);
                    recalled = List.copyOf(ranked);
                    reranked = true;
                }
            } catch (RuntimeException ex) {
                // 可选侧车不可用时保留本地 recalled 顺序，并记录追踪标识帮助排障。
                log.warn("RAG sidecar rerank fallback traceId={}", context.traceId(), ex);
            }
        }
        // 最终只返回请求数量的候选，引用编号随后从一开始重新生成。
        List<Chunk> selected = List.copyOf(recalled.subList(0, Math.min(topK, recalled.size())));
        return new SearchResult(candidates, selected, reranked, datasetIds.size(), topK);
    }

    /**
     * 将数据库行转换为带本地混合评分的候选。
     *
     * @param question 检索问题
     * @param row 已通过租户和权限过滤的数据库行
     * @return 候选对象；空正文返回 null
     */
    private Chunk toChunk(String question, Map<String, Object> row) {
        // 兼容不同数据库驱动返回的大小写列标签。
        String content = text(value(row, "content"));
        if (content.isBlank()) {
            return null;
        }
        // 词法分衡量查询覆盖和重叠密度，语义代理额外奖励轨交领域同义词。
        double bm25 = lexicalScore(question, content);
        double vector = semanticScore(question, content);
        // 当前基线使用加权融合，生产向量检索可在同一候选接口中替换 vector 分。
        double fused = 0.7 * vector + 0.3 * bm25;
        Object rawDocument = value(row, "file_name");
        long docId = number(value(row, "doc_id"));
        // 文档名缺失时生成稳定占位名，不向模型暴露 null 字符串。
        String document = rawDocument == null || String.valueOf(rawDocument).isBlank()
                ? "document-" + docId : String.valueOf(rawDocument);
        Object rawPage = value(row, "page_no");
        // 页码必须是正整数，缺失或异常时安全回退到第一页。
        int page = rawPage instanceof Number pageNumber ? Math.max(1, pageNumber.intValue()) : 1;
        return new Chunk(number(value(row, "chunk_id")), docId, number(value(row, "dataset_id")),
                document, content, page, text(value(row, "section")), text(value(row, "data_level")),
                vector, bm25, fused, null);
    }

    /**
     * 将候选转换为调试响应 Map。
     *
     * @param chunk 待映射候选
     * @param includeSnippet 是否返回最终引用摘要
     * @return 可序列化的稳定字段集合
     */
    private Map<String, Object> chunkMap(Chunk chunk, boolean includeSnippet) {
        // LinkedHashMap 保持调试页面字段顺序，便于人工比较不同检索配置。
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("chunkId", chunk.chunkId());
        item.put("docId", chunk.docId());
        item.put("datasetId", chunk.datasetId());
        item.put("document", chunk.document());
        item.put("page", chunk.page());
        item.put("section", chunk.section());
        item.put("dataLevel", chunk.dataLevel());
        item.put("content", snippet(chunk.content()));
        item.put("vectorScore", round(chunk.vectorScore()));
        item.put("bm25Score", round(chunk.bm25Score()));
        item.put("fusedScore", round(chunk.fusedScore()));
        // 未启用侧车时不输出空字段，避免前端误以为重排失败。
        if (chunk.sidecarScore() != null) {
            item.put("sidecarScore", round(chunk.sidecarScore()));
        }
        item.put("score", round(chunk.finalScore()));
        if (includeSnippet) {
            item.put("snippet", snippet(chunk.content()));
        }
        return item;
    }

    /**
     * 解析逗号分隔的知识集 ID，并去重和限制数量。
     *
     * @param raw 应用绑定快照
     * @return 正整数知识集 ID 列表
     */
    private List<Long> parseDatasetIds(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        // 先按逗号拆分，任何非法或非正 ID 都拒绝整个请求，避免静默检索错误知识集。
        List<Long> ids = Arrays.stream(raw.split(",")).map(String::trim).filter(value -> !value.isEmpty())
                .map(this::parseDatasetId).distinct().toList();
        if (ids.size() > MAX_DATASETS) {
            throw ApiException.badRequest("Too many dataset ids");
        }
        return ids;
    }

    /**
     * 将单个知识集 ID 字符串转换为正长整数。
     *
     * @param raw 去除空格后的 ID 文本
     * @return 正整数 ID
     */
    private long parseDatasetId(String raw) {
        try {
            long id = Long.parseLong(raw);
            if (id <= 0) {
                throw new NumberFormatException("non-positive id");
            }
            return id;
        } catch (NumberFormatException ex) {
            throw ApiException.badRequest("Invalid dataset id");
        }
    }

    /**
     * 计算无额外依赖的词法相关度。
     *
     * @param question 检索问题
     * @param content 候选正文
     * @return 零到一的词法分数
     */
    private double lexicalScore(String question, String content) {
        Set<String> queryTokens = tokens(question);
        Set<String> contentTokens = tokens(content);
        // 统计查询词元在正文中的覆盖数量。
        long overlap = queryTokens.stream().filter(contentTokens::contains).count();
        // 召回率衡量查询覆盖，密度项使用平方根惩罚长正文但不会完全忽略词频证据。
        double recall = queryTokens.isEmpty() ? 0.0 : (double) overlap / queryTokens.size();
        double density = contentTokens.isEmpty() ? 0.0 : (double) overlap / Math.sqrt(contentTokens.size());
        return Math.min(1.0, recall * 0.75 + density * 0.25);
    }

    /**
     * 使用轨道交通同义词计算演示语义代理分。
     *
     * @param question 检索问题
     * @param content 候选正文
     * @return 零到一的语义代理分数
     */
    private double semanticScore(String question, String content) {
        // 语义代理以词法分为基础，再叠加领域同义词共现奖励。
        double base = lexicalScore(question, content);
        String normalizedQuestion = question.toLowerCase(Locale.ROOT);
        String normalizedContent = content.toLowerCase(Locale.ROOT);
        double bonus = 0.0;
        for (Map.Entry<String, List<String>> entry : SYNONYMS.entrySet()) {
            if (!normalizedQuestion.contains(entry.getKey())) {
                continue;
            }
            // 每个同义词增加零点零三五，最终仍限制在一以内。
            bonus += entry.getValue().stream().filter(normalizedContent::contains).count() * 0.035;
        }
        return Math.min(1.0, base + bonus);
    }

    /**
     * 构建英文词元和中文相邻字符二元组。
     *
     * @param text 待分词文本
     * @return 去重后的词元集合
     */
    private Set<String> tokens(String text) {
        Set<String> tokens = new HashSet<>();
        // 非字母数字符号统一转为空格，英文按空格分词，中文依赖二元组近似分词。
        String normalized = text.toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{Nd}]+", " ");
        for (String word : normalized.split("\\s+")) {
            if (word.length() > 1) {
                tokens.add(word);
            }
        }
        // 相邻字母或数字二元组让“受电弓”“升弓”等中文词无需外部分词器也能匹配。
        for (int index = 0; index < normalized.length() - 1; index++) {
            char current = normalized.charAt(index);
            char next = normalized.charAt(index + 1);
            if (Character.isLetterOrDigit(current) && Character.isLetterOrDigit(next)) {
                tokens.add(normalized.substring(index, index + 2));
            }
        }
        return tokens;
    }

    /**
     * 截断引用摘要，避免调试接口和引用列表返回超大正文。
     *
     * @param content 原始正文
     * @return 最多四百字符的摘要
     */
    private String snippet(String content) {
        return content.length() <= MAX_SNIPPET ? content : content.substring(0, MAX_SNIPPET);
    }

    /**
     * 将评分四舍五入到四位小数，仅用于稳定输出，不改变排序时的全精度分数。
     *
     * @param value 原始分数
     * @return 四位小数分数
     */
    private double round(double value) {
        return Math.round(value * 10000.0) / 10000.0;
    }

    /**
     * 兼容不同数据库驱动的列名大小写。
     *
     * @param row 数据库行
     * @param key 小写列名
     * @return 原始值，不存在时返回 null
     */
    private Object value(Map<String, Object> row, String key) {
        Object value = row.get(key);
        return value != null ? value : row.get(key.toUpperCase(Locale.ROOT));
    }

    /**
     * 安全将数据库数字转换为 long。
     *
     * @param value 原始值
     * @return 长整数，缺失或非数字时返回零
     */
    private long number(Object value) {
        return value instanceof Number number ? number.longValue() : 0L;
    }

    /**
     * 安全将数据库值转换为字符串。
     *
     * @param value 原始值
     * @return 字符串，缺失时返回空字符串
     */
    private String text(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    /**
     * 不可变检索候选，保存来源元数据、本地评分和可选侧车评分。
     *
     * @param chunkId 切片主键
     * @param docId 文档主键
     * @param datasetId 知识集主键
     * @param document 文档文件名
     * @param content 切片正文
     * @param page 页码
     * @param section 章节名
     * @param dataLevel 文档密级
     * @param vectorScore 语义代理分
     * @param bm25Score 词法分
     * @param fusedScore 本地融合分
     * @param sidecarScore 可选侧车分数，未重排时为 null
     */
    private record Chunk(long chunkId, long docId, long datasetId, String document, String content,
                         int page, String section, String dataLevel, double vectorScore,
                         double bm25Score, double fusedScore, Double sidecarScore) {
        /**
         * 计算最终排序分，有侧车分时按本地六五、侧车三五融合。
         *
         * @return 最终排序分
         */
        private double finalScore() {
            return sidecarScore == null ? fusedScore : fusedScore * 0.65 + sidecarScore * 0.35;
        }

        /**
         * 返回仅替换侧车评分的新候选，保持原记录不可变。
         *
         * @param score 已校验的侧车分数
         * @return 带侧车评分的新候选
         */
        private Chunk withSidecarScore(double score) {
            return new Chunk(chunkId, docId, datasetId, document, content, page, section, dataLevel,
                    vectorScore, bm25Score, fusedScore, score);
        }
    }

    /**
     * 一次检索的中间结果。
     *
     * @param candidates 重排前召回候选
     * @param selected 重排后最终候选
     * @param reranked 是否实际采用侧车结果
     * @param datasetCount 本次实际查询的知识集数量
     * @param topK 最终返回数量
     */
    private record SearchResult(List<Chunk> candidates, List<Chunk> selected, boolean reranked,
                                int datasetCount, int topK) {
    }
}
