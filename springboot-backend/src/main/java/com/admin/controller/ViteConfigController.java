package com.admin.controller;


import com.admin.common.annotation.RequireRole;
import com.admin.common.lang.R;
import com.admin.entity.ViteConfig;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * <p>
 *  网站配置控制器
 * </p>
 *
 * @author QAQ
 * @since 2025-07-24
 */
@RestController
@RequestMapping("/api/v1/config")
public class ViteConfigController extends BaseController {
    private static final Set<String> MANAGED_KEYS = Set.of("app_name", "captcha_enabled", "captcha_type");


    /**
     * 获取所有网站配置
     * 管理员读取可通过网站配置页面修改的项目
     */
    @RequireRole
    @PostMapping("/list")
    public R getConfigs() {
        Map<String, String> values = new LinkedHashMap<>();
        for (ViteConfig config : viteConfigService.list(new QueryWrapper<ViteConfig>().in("name", MANAGED_KEYS))) {
            values.put(config.getName(), config.getValue());
        }
        return R.ok(values);
    }

    /**
     * 根据配置名获取配置值
     * 前端无需权限即可访问，用于获取特定配置
     */
    @PostMapping("/get")
    public R getConfigByName(@RequestBody Map<String, Object> params) {
        if (!(params.get("name") instanceof String name) || !MANAGED_KEYS.contains(name)) {
            return R.err(404, "配置不存在");
        }
        return viteConfigService.getConfigByName(name);
    }

    /**
     * 批量更新网站配置
     * 需要管理员权限
     */
    @RequireRole
    @PostMapping("/update")
    public R updateConfigs(@RequestBody Map<String, String> configMap) {
        if (!MANAGED_KEYS.containsAll(configMap.keySet()) || configMap.containsValue(null)) {
            return R.err("配置项无效");
        }
        return viteConfigService.updateConfigs(configMap);
    }

    /**
     * 更新单个配置项
     * 需要管理员权限
     */
    @RequireRole
    @PostMapping("/update-single")
    public R updateConfig(@RequestBody Map<String, Object> params) {
        if (!(params.get("name") instanceof String name) || !MANAGED_KEYS.contains(name)
                || !(params.get("value") instanceof String value)) return R.err("配置项无效");
        return viteConfigService.updateConfig(name, value);
    }

}
