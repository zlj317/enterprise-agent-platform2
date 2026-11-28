package com.railway.agent.common;

import com.railway.agent.contract.ApiResponse;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 跨域只读查询入口；写操作必须通过领域 API 或事件完成。 */
@RestController
@RequestMapping("/internal/resources")
public class InternalResourceController {
    /** 当前服务白名单资源。 */
    private final ResourceCrudService resources;

    /** 注入资源服务。 */
    public InternalResourceController(ResourceCrudService resources) {
        this.resources = resources;
    }

    /** 按租户读取其他服务拥有的资源，过滤器已验证服务身份。 */
    @GetMapping("/{resource}/{id}")
    public ApiResponse<Map<String, Object>> get(@PathVariable String resource, @PathVariable long id) {
        return ApiResponse.ok(resources.get(resource, id));
    }

    /** 返回租户范围内的计数与数值合计，字段和列名均由资源目录及表元数据校验。 */
    @GetMapping("/{resource}/summary")
    public ApiResponse<Map<String, Object>> summary(@PathVariable String resource,
                                                    @RequestParam(required = false) String field,
                                                    @RequestParam(required = false) String value,
                                                    @RequestParam(required = false) String sums) {
        return ApiResponse.ok(resources.summarize(resource, field, value, parseSums(sums)));
    }

    /** 返回首条脱敏配置记录；无匹配时返回空 Map，避免内部响应省略 data 字段。 */
    @GetMapping("/{resource}/first")
    public ApiResponse<Map<String, Object>> first(@PathVariable String resource,
                                                  @RequestParam(required = false) String field,
                                                  @RequestParam(required = false) String value) {
        return ApiResponse.ok(resources.findFirst(resource, field, value));
    }

    /** 将逗号分隔的合计列解析为有界列表，空白项不进入 SQL。 */
    private List<String> parseSums(String sums) {
        if (sums == null || sums.isBlank()) {
            return List.of();
        }
        return Arrays.stream(sums.split(",")).map(String::trim).filter(value -> !value.isEmpty()).toList();
    }
}
