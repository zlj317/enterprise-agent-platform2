package com.railway.agent.common;

import com.railway.agent.contract.ApiResponse;
import org.springframework.web.bind.annotation.GetMapping;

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
}
