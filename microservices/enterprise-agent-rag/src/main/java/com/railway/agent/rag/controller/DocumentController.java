package com.railway.agent.rag.controller;

import com.railway.agent.contract.ApiException;
import com.railway.agent.contract.ApiResponse;
import com.railway.agent.contract.CallContext;
import com.railway.agent.contract.CallContextHolder;
import com.railway.agent.contract.IdGenerator;
import com.railway.agent.contract.PageResult;
import com.railway.agent.contract.ServiceHeaders;
import com.railway.agent.rag.service.DocumentService;
import com.railway.agent.rag.storage.PreviewSignatureService;
import com.railway.agent.rag.vo.DocumentContent;
import com.railway.agent.rag.vo.DocumentDownloadVO;
import com.railway.agent.rag.vo.DocumentUploadVO;
import com.railway.agent.rag.vo.DocumentVO;
import org.springframework.core.io.InputStreamResource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/** 文档上传、任务进度、预览和下载接口；控制器不直接访问数据库或对象存储。 */
@RestController
@RequestMapping("/api/v1/kb")
public class DocumentController {
    /** 文档领域服务。 */
    private final DocumentService documents;
    /** 本地预览签名校验器。 */
    private final PreviewSignatureService previewSigner;

    /** 注入文档服务和签名校验器。 */
    public DocumentController(DocumentService documents, PreviewSignatureService previewSigner) {
        this.documents = documents;
        this.previewSigner = previewSigner;
    }

    /** 上传一批文档并返回调度任务 ID。 */
    @PostMapping("/datasets/{datasetId}/documents")
    public ApiResponse<DocumentUploadVO> upload(@PathVariable long datasetId,
                                                @RequestPart("files") List<MultipartFile> files,
                                                @RequestHeader(ServiceHeaders.IDEMPOTENCY_KEY) String key) {
        return ApiResponse.ok(documents.upload(CallContextHolder.current(), datasetId, files, key));
    }

    /** 分页查询知识集文档和解析状态。 */
    @GetMapping("/datasets/{datasetId}/documents")
    public ApiResponse<PageResult<DocumentVO>> list(@PathVariable long datasetId,
                                                    @RequestParam(defaultValue = "1") int page,
                                                    @RequestParam(defaultValue = "20") int size) {
        return ApiResponse.ok(documents.documents(CallContextHolder.current(), datasetId, page, size));
    }

    /** 返回知识集最多二百条公开切片，兼容单体版知识库调试标签页。 */
    @GetMapping("/datasets/{datasetId}/chunks")
    public ApiResponse<List<Map<String, Object>>> chunks(@PathVariable long datasetId) {
        return ApiResponse.ok(documents.chunks(CallContextHolder.current(), datasetId));
    }

    /** 查询单个文档进度。 */
    @GetMapping("/documents/{docId}")
    public ApiResponse<DocumentVO> get(@PathVariable long docId) {
        return ApiResponse.ok(documents.document(CallContextHolder.current(), docId));
    }

    /** 兼容单体版预览别名；两个路径共用同一权限、密级检查和签名存储逻辑。 */
    @GetMapping({"/documents/{docId}/preview", "/files/{docId}/preview-url"})
    public ApiResponse<DocumentDownloadVO> preview(@PathVariable long docId) {
        return ApiResponse.ok(documents.preview(CallContextHolder.current(), docId));
    }

    /** 幂等软删除知识集及其受治理的子记录，防止已删除内容继续参与检索。 */
    @DeleteMapping("/datasets/{datasetId}")
    public ApiResponse<Map<String, Object>> deleteDataset(@PathVariable long datasetId,
            @RequestHeader(ServiceHeaders.IDEMPOTENCY_KEY) String key) {
        return ApiResponse.ok(documents.deleteDataset(CallContextHolder.current(), datasetId, key));
    }

    /** 验证本地预览签名后流式返回内容；该端点不依赖浏览器 Bearer 头。 */
    @GetMapping("/documents/{docId}/content")
    public ResponseEntity<InputStreamResource> content(@PathVariable long docId,
                                                       @RequestParam long tenantId,
                                                       @RequestParam long expires,
                                                       @RequestParam String signature) {
        if (!previewSigner.valid(tenantId, docId, expires, signature)) {
            throw ApiException.unauthorized("INVALID_PREVIEW_SIGNATURE", "INVALID_PREVIEW_SIGNATURE");
        }
        // 签名已验证租户和文档绑定，这里才构造仅够读取内容的内部身份。
        CallContext previewContext = new CallContext(0, tenantId, "preview", "Preview",
                List.of("SYSTEM"), List.of("kb:doc:preview"), IdGenerator.nextHex(), "en", null);
        DocumentContent content = documents.content(previewContext, docId);
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.parseMediaType(content.contentType()));
        headers.setContentDisposition(ContentDisposition.attachment()
                .filename(content.fileName(), StandardCharsets.UTF_8).build());
        headers.setCacheControl("no-store");
        headers.setContentLength(content.size());
        return ResponseEntity.ok().headers(headers).body(new InputStreamResource(content.input()));
    }
}
