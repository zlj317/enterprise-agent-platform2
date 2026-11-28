package com.railway.agent.common;

import com.railway.agent.contract.ApiException;
import com.railway.agent.contract.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authorization.AuthorizationDeniedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.servlet.NoHandlerFoundException;

/** 将领域、安全和框架异常统一转换为稳定错误响应。 */
@RestControllerAdvice
public class ApiExceptionHandler {
    /** 本地化消息协作者。 */
    private final LocalizedMessages messages;

    /** 注入本地化服务。 */
    public ApiExceptionHandler(LocalizedMessages messages) {
        this.messages = messages;
    }

    /** 处理业务异常并保留原始机器错误码。 */
    @ExceptionHandler(ApiException.class)
    public ResponseEntity<ApiResponse<Void>> handleApi(ApiException ex, HttpServletRequest request) {
        return failure(ex.getCode(), ex.getMessageKey(), ex.getErrorCode(),
                messages.resolve(request, ex.getMessageKey(), ex.getMessage()), request);
    }

    /** Bean Validation 不向客户端暴露原始英文字段拼接。 */
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ApiResponse<Void>> handleValidation(Exception ex, HttpServletRequest request) {
        return failure(422, "VALIDATION_FAILED", "VALIDATION_FAILED",
                messages.resolve(request, "VALIDATION_FAILED", ex.getMessage()), request);
    }

    /** 上传超限返回独立稳定错误类别。 */
    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<ApiResponse<Void>> handleUpload(Exception ex, HttpServletRequest request) {
        return failure(413, "UPLOAD_TOO_LARGE", "UPLOAD_TOO_LARGE",
                messages.resolve(request, "UPLOAD_TOO_LARGE", ex.getMessage()), request);
    }

    /** 权限拒绝与资源不存在分别映射到 403 和 404。 */
    @ExceptionHandler({AuthorizationDeniedException.class, org.springframework.security.access.AccessDeniedException.class})
    public ResponseEntity<ApiResponse<Void>> handleDenied(Exception ex, HttpServletRequest request) {
        return failure(403, "PERMISSION_DENIED", "PERMISSION_DENIED",
                messages.resolve(request, "PERMISSION_DENIED", ex.getMessage()), request);
    }

    /** 未匹配路由不泄露内部路径信息。 */
    @ExceptionHandler(NoHandlerFoundException.class)
    public ResponseEntity<ApiResponse<Void>> handleMissing(Exception ex, HttpServletRequest request) {
        return failure(404, "RESOURCE_NOT_FOUND", "RESOURCE_NOT_FOUND",
                messages.resolve(request, "RESOURCE_NOT_FOUND", ex.getMessage()), request);
    }

    /** 未预期异常记录后由服务层统一处理，响应不返回堆栈。 */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiResponse<Void>> handleUnexpected(Exception ex, HttpServletRequest request) {
        return failure(500, "INTERNAL_ERROR", "INTERNAL_ERROR",
                messages.resolve(request, "INTERNAL_ERROR", ex.getMessage()), request);
    }

    /** 构造带 Content-Language 的统一失败响应。 */
    private ResponseEntity<ApiResponse<Void>> failure(int status, String key, String errorCode,
                                                       String message, HttpServletRequest request) {
        String language = request.getHeader("Accept-Language");
        return ResponseEntity.status(status)
                .header("Content-Language", language == null ? "en" : language)
                .body(ApiResponse.fail(status, message, key, errorCode));
    }
}
