package com.railway.agent.common;

import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.multipart.MaxUploadSizeExceededException;

/** 将框架和服务层异常统一转换为带稳定错误标识的本地化响应。 */
@RestControllerAdvice
public class GlobalExceptionHandler {
    /** 仅在服务端记录完整异常，避免向 API 调用方暴露堆栈。 */
    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    /** 复用认证过滤器的语言协商逻辑。 */
    private final LocalizedMessageService messages;

    /** 注入本地化消息服务。 */
    public GlobalExceptionHandler(LocalizedMessageService messages) {
        this.messages = messages;
    }

    /** 保留 ApiException 的 HTTP 状态和稳定错误码，并按请求语言返回文案。 */
    @ExceptionHandler(ApiException.class)
    public ResponseEntity<ApiResponse<Void>> handleApi(ApiException ex, HttpServletRequest request) {
        String message = messages.resolve(request, ex.getMessageKey(), ex.getMessage());
        return failure(ex.getCode(), request, ex.getMessageKey(), ex.getErrorCode(), message);
    }

    /** 将 Spring Security 拒绝异常统一为不泄露细节的 403 响应。 */
    @ExceptionHandler({AccessDeniedException.class, org.springframework.security.authorization.AuthorizationDeniedException.class})
    public ResponseEntity<ApiResponse<Void>> handleDenied(Exception ex, HttpServletRequest request) {
        return failure(403, request, "PERMISSION_DENIED", "PERMISSION_DENIED",
                messages.resolve(request, "PERMISSION_DENIED", "You do not have permission to perform this operation"));
    }

    /** Bean Validation 只返回稳定的字段校验键，具体字段由前端表单规则提示。 */
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ApiResponse<Void>> handleValidation(MethodArgumentNotValidException ex, HttpServletRequest request) {
        return failure(400, request, "VALIDATION_FAILED", "VALIDATION_FAILED",
                messages.resolve(request, "VALIDATION_FAILED", "One or more fields are invalid"));
    }

    /** Multipart 上传超过限制时返回稳定的错误提示。 */
    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<ApiResponse<Void>> handleUpload(MaxUploadSizeExceededException ex, HttpServletRequest request) {
        return failure(400, request, "UPLOAD_TOO_LARGE", "UPLOAD_TOO_LARGE",
                messages.resolve(request, "UPLOAD_TOO_LARGE", "File exceeds the 200MB limit"));
    }

    /** 记录完整异常并返回通用 500，禁止向客户端泄露内部实现。 */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiResponse<Void>> handleUnexpected(Exception ex, HttpServletRequest request) {
        log.error("Unhandled request failure: {} {}", request.getMethod(), request.getRequestURI(), ex);
        return failure(500, request, "INTERNAL_ERROR", "INTERNAL_ERROR",
                messages.resolve(request, "INTERNAL_ERROR", "The platform encountered an internal error. Please retry or contact an administrator."));
    }

    /** 统一构造响应并声明内容语言，便于缓存和调用方核验协商结果。 */
    private ResponseEntity<ApiResponse<Void>> failure(int status, HttpServletRequest request,
                                                      String messageKey, String errorCode, String message) {
        return ResponseEntity.status(status)
                .header("Content-Language", request.getLocale().getLanguage())
                .body(ApiResponse.fail(status, message, messageKey, errorCode));
    }
}
