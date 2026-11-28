package com.railway.agent.model.controller;

import com.railway.agent.contract.ApiResponse;
import com.railway.agent.contract.CallContextHolder;
import com.railway.agent.model.service.ModelGatewayService;
import com.railway.agent.model.vo.ModelTestVO;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** 模型域管理接口；通用配置 CRUD 由资源目录端点提供。 */
@RestController
@RequestMapping("/api/v1/models")
public class ModelController {
    /** 模型领域服务。 */
    private final ModelGatewayService models;

    /** 注入模型服务。 */
    public ModelController(ModelGatewayService models) {
        this.models = models;
    }

    /** 测试模型连通性。 */
    @PostMapping("/test")
    public ApiResponse<Map<String, Object>> test(@Valid @RequestBody ModelTestVO request) {
        return ApiResponse.ok(models.test(CallContextHolder.current(), request));
    }

    /** 查询租户用量聚合。 */
    @GetMapping("/usage")
    public ApiResponse<Map<String, Object>> usage(@RequestParam(defaultValue = "30") int days) {
        return ApiResponse.ok(models.usage(CallContextHolder.current(), days));
    }
}
