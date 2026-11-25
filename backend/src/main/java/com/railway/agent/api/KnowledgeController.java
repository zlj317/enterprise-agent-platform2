package com.railway.agent.api;

import com.railway.agent.common.*;
import com.railway.agent.security.AuthUser;
import com.railway.agent.security.AuditService;
import com.railway.agent.security.PermissionService;
import com.railway.agent.service.KnowledgeService;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;

/** 知识库 API：负责文档接入、检索、明细检查以及带签名的文件预览。 */
@RestController
@RequestMapping("/api/v1/kb")
public class KnowledgeController {
    /** 负责文档解析、切片、检索以及租户隔离的文件路径解析。 */
    private final KnowledgeService knowledge;
    /** 校验知识库管理和文件预览权限。 */
    private final PermissionService permissions;
    /** 将文档上传和知识库删除操作写入租户审计链。 */
    private final AuditService audit;
    /** 通过白名单仓库提供租户隔离的文档和切片明细查询。 */
    private final JdbcRepository repository;
    /** 客户端重试上传或删除时避免重复执行副作用。 */
    private final IdempotencyService idempotency;
    /** 仅保存在服务端的短期预览 URL HMAC 密钥，绝不下发给浏览器。 */
    private final String signingSecret;

    /** 注入依赖；非演示环境未安全配置预览签名密钥时立即启动失败。 */
    public KnowledgeController(KnowledgeService knowledge, PermissionService permissions, AuditService audit,
                               JdbcRepository repository, IdempotencyService idempotency,
                               @org.springframework.beans.factory.annotation.Value("${app.preview.secret:}") String signingSecret,
                               @org.springframework.beans.factory.annotation.Value("${app.demo-mode:false}") boolean demoMode) {
        // 演示环境允许使用内置密钥；真实部署必须显式提供足够熵的独立密钥。
        if (!demoMode && (signingSecret == null || signingSecret.isBlank()
                || signingSecret.equals("railway-demo-preview-secret") || signingSecret.length() < 32)) {
            throw new IllegalStateException("PREVIEW_SIGNING_SECRET must be set to at least 32 characters outside demo mode");
        }
        this.knowledge = knowledge;
        this.permissions = permissions;
        this.audit = audit;
        this.repository = repository;
        this.idempotency = idempotency;
        this.signingSecret = signingSecret;
    }

    /** 上传一批文件、创建解析任务，并仅在审计中记录数量和任务元数据。 */
    @PostMapping("/datasets/{datasetId}/documents")
    public ApiResponse<KnowledgeService.UploadResult> upload(@AuthenticationPrincipal AuthUser user,
            @PathVariable long datasetId, @RequestPart("files") List<MultipartFile> files,
            @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        if (key == null || key.isBlank()) {
            throw ApiException.badRequest("Idempotency-Key header is required");
        }
        return ApiResponse.ok(idempotency.execute(user.userId() + ":upload:" + datasetId + ":" + key, () -> {
            KnowledgeService.UploadResult result = knowledge.upload(user, datasetId, files);
            audit.record(user, "DOCUMENT_UPLOAD", "KB", String.valueOf(datasetId),
                    Map.of("count", result.documents().size(), "taskId", result.taskId()));
            return result;
        }));
    }

    /** 校验租户和知识集归属后，在内存中分页返回文档列表。 */
    @GetMapping("/datasets/{datasetId}/documents")
    public ApiResponse<PageResult<Map<String, Object>>> documents(@AuthenticationPrincipal AuthUser user,
            @PathVariable long datasetId, @RequestParam(defaultValue = "1") int page, @RequestParam(defaultValue = "20") int size) {
        permissions.require(user, "kb:manage");
        knowledge.dataset(datasetId, user.tenantId());
        // 通用仓库负责租户隔离；这里再按知识集过滤，避免返回其他知识集的文档。
        List<Map<String, Object>> all = repository.all("kb_document", user.tenantId()).stream()
                .filter(d -> Objects.equals(d.get("datasetId"), (long) datasetId)).toList();
        // 切片前先限制页码和每页数量，防止恶意分页参数造成越界或过量返回。
        int safePage = Math.max(page, 1);
        int safeSize = Math.min(Math.max(size, 1), 500);
        int from = Math.min((safePage - 1) * safeSize, all.size());
        List<Map<String, Object>> records = repository.snakeCase(all.subList(from, Math.min(from + safeSize, all.size())));
        return ApiResponse.ok(new PageResult<>(records, all.size(), safePage, safeSize));
    }

    /** 最多返回 200 条租户所有的切片，供知识库调试和检查使用。 */
    @GetMapping("/datasets/{datasetId}/chunks")
    public ApiResponse<List<Map<String, Object>>> chunks(@AuthenticationPrincipal AuthUser user, @PathVariable long datasetId) {
        permissions.require(user, "kb:manage");
        knowledge.dataset(datasetId, user.tenantId());
        return ApiResponse.ok(repository.snakeCase(repository.all("kb_chunk", user.tenantId()).stream()
                .filter(c -> Objects.equals(c.get("datasetId"), (long) datasetId)).limit(200).toList()));
    }

    /** 执行混合检索，可选择侧车重排；未指定时默认返回五条结果。 */
    @PostMapping("/search")
    public ApiResponse<Map<String, Object>> search(@AuthenticationPrincipal AuthUser user, @RequestBody SearchRequest request) {
        return ApiResponse.ok(knowledge.search(user, request.question(), request.datasetIds(), request.topK() == null ? 5 : request.topK(), request.rerank() == null || request.rerank()));
    }

    /** 校验文档权限并签发有效期五分钟的 HMAC 签名内容 URL。 */
    @GetMapping("/files/{docId}/preview-url")
    public ApiResponse<Map<String, Object>> previewUrl(@AuthenticationPrincipal AuthUser user, @PathVariable long docId) {
        permissions.require(user, "kb:doc:preview");
        Map<String, Object> document = knowledge.document(docId, user.tenantId());
        // 将租户、文档和过期时间绑定在一起，任何一项都不能被单独篡改。
        long expires = Instant.now().plusSeconds(300).getEpochSecond();
        String payload = user.tenantId() + ":" + docId + ":" + expires;
        String token = hmac(payload);
        String url = "/api/v1/files/" + docId + "/content?tenantId=" + user.tenantId() + "&expires=" + expires + "&signature=" + token;
        return ApiResponse.ok(Map.of("url", url, "file_name", document.get("file_name"), "file_type", document.get("file_type"),
                "expires_at", Instant.ofEpochSecond(expires).toString(), "ttl_seconds", 300));
    }

    /** 仅凭签名 URL 返回文件字节，使 img/iframe 预览无需携带 Bearer 请求头。 */
    @GetMapping("/files/{docId}/content")
    public ResponseEntity<Resource> content(@PathVariable long docId, @RequestParam long tenantId,
                                            @RequestParam long expires, @RequestParam String signature) {
        // 在查询数据库或访问文件系统之前拒绝已过期的链接。
        if (expires < Instant.now().getEpochSecond()) {
            throw ApiException.forbidden("Preview URL expired");
        }
        String payload = tenantId + ":" + docId + ":" + expires;
        // 常量时间比较可避免通过响应时间泄露有效 HMAC 的前缀。
        if (!java.security.MessageDigest.isEqual(hmac(payload).getBytes(StandardCharsets.US_ASCII), signature.getBytes(StandardCharsets.US_ASCII))) {
            throw ApiException.forbidden("Invalid preview signature");
        }
        // 始终通过租户隔离服务解析已存储路径，绝不使用客户端提供的文件名。
        Path path = knowledge.documentPath(docId, tenantId);
        Map<String, Object> document = knowledge.document(docId, tenantId);
        String fileName = String.valueOf(document.get("file_name"));
        Resource resource = new FileSystemResource(path);
        // 未知格式统一按二进制下载，不信任可能被攻击者控制的 MIME 元数据。
        MediaType type = MediaType.APPLICATION_OCTET_STREAM;
        String name = fileName.toLowerCase(Locale.ROOT);
        if (name.endsWith(".pdf")) type = MediaType.APPLICATION_PDF;
        else if (name.endsWith(".png")) type = MediaType.IMAGE_PNG;
        else if (name.endsWith(".jpg") || name.endsWith(".jpeg")) type = MediaType.IMAGE_JPEG;
        else if (name.endsWith(".txt") || name.endsWith(".md") || name.endsWith(".csv")) type = MediaType.TEXT_PLAIN;
        return ResponseEntity.ok().contentType(type).header("Content-Disposition",
                ContentDisposition.inline().filename(fileName, StandardCharsets.UTF_8).build().toString()).body(resource);
    }

    /** 删除知识集及其受治理的子记录，并追加级联审计事件。 */
    @DeleteMapping("/datasets/{datasetId}")
    public ApiResponse<Void> deleteDataset(@AuthenticationPrincipal AuthUser user, @PathVariable long datasetId,
            @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        if (key == null || key.isBlank()) throw ApiException.badRequest("Idempotency-Key header is required");
        idempotency.execute(user.userId() + ":delete-kb:" + datasetId + ":" + key, () -> {
            knowledge.deleteDataset(user, datasetId);
            audit.record(user, "DATASET_DELETE", "KB", String.valueOf(datasetId), Map.of("cascade", "documents,chunks,vectors,cache"));
            return null;
        });
        return ApiResponse.ok("Knowledge base deleted", null);
    }

    /** 检索入参；topK/rerank 为空时采用控制器默认值，而不是关闭检索。 */
    public record SearchRequest(String question, List<Long> datasetIds, Integer topK, Boolean rerank) {}

    /** 对规范化载荷字符串计算小写十六进制 HMAC-SHA-256 签名。 */
    private String hmac(String value) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(signingSecret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return java.util.HexFormat.of().formatHex(mac.doFinal(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }
}
