package com.obs.overlay.ai.controller;

import com.obs.overlay.ai.config.AiProperties;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

/**
 * 双端口（8080 主面板 + 3001 AI 独立单挂端口）根路径路由控制器。
 *
 * <ul>
 *   <li>当请求来自独立单挂端口（默认 {@code 3001}）访问 {@code /} 时，直接转发至 {@code /ai.html}，
 *       与原 3001 独立服务体验 100% 一致；</li>
 *   <li>当请求来自主端口（{@code 8080}）访问 {@code /} 时，转发至 {@code /admin.html}；</li>
 *   <li>同时在任一端口提供 {@code /ai} 便捷入口直接打开 {@code /ai.html}。</li>
 * </ul>
 */
@Controller
public class AiStandalonePageController {

    private final AiProperties aiProperties;

    public AiStandalonePageController(AiProperties aiProperties) {
        this.aiProperties = aiProperties;
    }

    @GetMapping("/")
    public String rootPage(HttpServletRequest request) {
        int standalonePort = aiProperties == null ? 3001 : aiProperties.getStandalonePort();
        if (standalonePort > 0 && request.getLocalPort() == standalonePort) {
            return "forward:/ai.html";
        }
        return "forward:/admin.html";
    }

    @GetMapping({"/ai", "/ai/"})
    public String standaloneAiPage() {
        return "forward:/ai.html";
    }
}
