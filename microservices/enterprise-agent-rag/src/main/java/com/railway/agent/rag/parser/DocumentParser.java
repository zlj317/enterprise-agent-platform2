package com.railway.agent.rag.parser;

import java.io.InputStream;
import java.util.List;

/** 文档解析契约；解析器只返回无副作用文本页，持久化与任务状态由领域服务负责。 */
public interface DocumentParser {
    /** 判断扩展名是否属于当前解析器能力范围。 */
    boolean supports(String extension);

    /** 解析输入流并保留页码或章节来源。 */
    List<ParsedPage> parse(InputStream input, String extension) throws Exception;

    /**
     * 解析后的来源页。
     *
     * @param page 页码或幻灯片序号
     * @param section 章节或工作表名称
     * @param content 规范化正文
     */
    record ParsedPage(int page, String section, String content) {
    }
}
