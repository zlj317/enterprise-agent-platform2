package com.railway.agent.model.controller;

import com.railway.agent.contract.CallContextHolder;
import com.railway.agent.model.service.ModelGatewayService;
import com.railway.agent.model.vo.ModelGenerateVO;
import com.railway.agent.model.vo.ModelGenerationVO;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/** 模型域内部接口；只允许已签名的 Agent Core 调用。 */
@RestController
@RequestMapping("/internal/model")
public class InternalModelController {
    /** 模型领域服务。 */
    private final ModelGatewayService models;

    /** 注入模型服务。 */
    public InternalModelController(ModelGatewayService models) {
        this.models = models;
    }

    /** 生成答案并写入 Token 用量事实。 */
    @PostMapping("/generate")
    public ModelGenerationVO generate(@Valid @RequestBody ModelGenerateVO request) {
        return models.generate(CallContextHolder.current(), request);
    }

    /** 向调度域提供近期用量投影，应用名称由调度域向 Agent Core 补齐。 */
    @GetMapping("/usage")
    public Map<String, Object> usage(@RequestParam(defaultValue = "30") int days) {
        return models.usage(CallContextHolder.current(), days);
    }

    /** 向配额域提供指定月份的账单分组，避免账单服务直查用量事实。 */
    @GetMapping("/usage/bills")
    public List<Map<String, Object>> billingGroups(@RequestParam String month) {
        return models.billingGroups(CallContextHolder.current(), month);
    }
}
