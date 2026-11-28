package com.obs.overlay.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.http.CacheControl;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.nio.file.Path;

/**
 * 全局 Web MVC 配置：
 * <ul>
 *   <li>开放 {@code /api/**} 跨域访问，方便 OBS 自定义浏览器 Dock 与外部预览页面调用。</li>
 *   <li>注册 {@code /assets/**} 热加载静态资源映射，按优先级依次从外部 {@code ./assets/}、
 *       开发态 {@code ./src/main/resources/static/assets/} 与 {@code classpath:/static/assets/} 查找素材，
 *       主播直接拖入新素材无需重新编译或重启服务即可访问（支持中文与空格文件名 URL 解码）。</li>
 * </ul>
 */
@Configuration
public class WebConfig implements WebMvcConfigurer {

    @Override
    public void addCorsMappings(CorsRegistry registry) {
        registry.addMapping("/api/**")
                .allowedOriginPatterns(
                        "http://localhost:8080",
                        "http://localhost:3001",
                        "http://127.0.0.1:8080",
                        "http://127.0.0.1:3001",
                        "*"
                )
                .allowedMethods("GET", "POST", "PUT", "DELETE", "OPTIONS")
                .allowedHeaders("*")
                .exposedHeaders("*");
    }

    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
        String externalAssets = toFileUriLocation(Path.of("assets"));
        String devStaticAssets = toFileUriLocation(Path.of("src", "main", "resources", "static", "assets"));

        registry.addResourceHandler("/assets/**")
                .addResourceLocations(
                        externalAssets,
                        devStaticAssets,
                        "classpath:/static/assets/"
                )
                .setCacheControl(CacheControl.noCache());
    }

    private static String toFileUriLocation(Path path) {
        String uri = path.toAbsolutePath().normalize().toUri().toString();
        return uri.endsWith("/") ? uri : uri + "/";
    }
}
