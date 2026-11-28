package com.railway.agent.common;

import com.railway.agent.config.LocalizationConfig;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.http.ResponseEntity;

import static org.assertj.core.api.Assertions.assertThat;

/** 验证请求语言协商与稳定错误契约，防止前端重新依赖英文原文。 */
class LocalizationContractTest {
    /** 中文请求头必须返回中文消息，同时保留机器可读错误键。 */
    @Test
    void localizesApiErrorsWithoutChangingStableKeys() {
        LocalizationConfig config = new LocalizationConfig();
        LocalizedMessageService messages = new LocalizedMessageService(config.messageSource(), config.localeResolver());
        GlobalExceptionHandler handler = new GlobalExceptionHandler(messages);
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Accept-Language", "zh-CN");

        ResponseEntity<ApiResponse<Void>> response = handler.handleApi(
                ApiException.unauthorized("AUTHENTICATION_REQUIRED", "AUTHENTICATION_REQUIRED"), request);

        assertThat(response.getStatusCode().value()).isEqualTo(401);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().message()).contains("登录");
        assertThat(response.getBody().messageKey()).isEqualTo("AUTHENTICATION_REQUIRED");
        assertThat(response.getBody().errorCode()).isEqualTo("AUTHENTICATION_REQUIRED");
    }

    /** 不支持的语言应回退英文，避免服务器区域设置改变默认响应。 */
    @Test
    void fallsBackToEnglishForUnsupportedLanguages() {
        LocalizationConfig config = new LocalizationConfig();
        LocalizedMessageService messages = new LocalizedMessageService(config.messageSource(), config.localeResolver());
        GlobalExceptionHandler handler = new GlobalExceptionHandler(messages);
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Accept-Language", "fr-FR");

        ApiResponse<Void> body = handler.handleApi(ApiException.notFound("Resource not found"), request).getBody();

        assertThat(body).isNotNull();
        assertThat(body.message()).isEqualTo("The resource does not exist or has been deleted.");
        assertThat(body.messageKey()).isEqualTo("RESOURCE_NOT_FOUND");
    }
}
