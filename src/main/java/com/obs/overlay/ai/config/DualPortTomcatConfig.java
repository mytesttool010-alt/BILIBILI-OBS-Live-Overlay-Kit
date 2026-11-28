package com.obs.overlay.ai.config;

import org.apache.catalina.connector.Connector;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.context.annotation.Configuration;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;

/**
 * 为内置 Tomcat 挂载独立 AI 副驾驶端口（默认 {@code 3001}），保持与主端口 {@code 8080} 双端口并存：
 * <ul>
 *   <li>主端口 {@code 8080}：提供 {@code /admin.html}（内置 AI 标签页）、{@code /overlay.html}、{@code /ai.html} 与全部 API。</li>
 *   <li>独立端口 {@code 3001}：专供 OBS Custom Browser Dock 直接单挂 {@code http://localhost:3001/}。</li>
 *   <li>若 {@code 3001} 端口已被外部进程占用，优雅降级仅使用 {@code 8080}，绝不阻塞主服务启动。</li>
 * </ul>
 */
@Configuration
public class DualPortTomcatConfig implements WebServerFactoryCustomizer<TomcatServletWebServerFactory> {

    private static final Logger log = LoggerFactory.getLogger(DualPortTomcatConfig.class);

    private final AiProperties aiProperties;
    private final int primaryPort;

    public DualPortTomcatConfig(
            AiProperties aiProperties,
            @Value("${server.port:8080}") int primaryPort) {
        this.aiProperties = aiProperties;
        this.primaryPort = primaryPort;
    }

    @Override
    public void customize(TomcatServletWebServerFactory factory) {
        int standalonePort = aiProperties.getStandalonePort();
        if (standalonePort <= 0) {
            log.info("[DualPortTomcat] Standalone AI port disabled (ai.standalone-port={}).", standalonePort);
            return;
        }
        if (primaryPort == 0 || standalonePort == primaryPort) {
            log.debug("[DualPortTomcat] Skipping extra connector (primaryPort={}, standalonePort={}).",
                    primaryPort, standalonePort);
            return;
        }
        if (!isPortAvailable(standalonePort)) {
            log.warn("[DualPortTomcat] Standalone AI port {} is already in use; gracefully degrading to primary port {} only. "
                    + "AI Assistant remains fully accessible at http://localhost:{}/ai.html",
                    standalonePort, primaryPort, primaryPort);
            return;
        }

        Connector connector = new Connector(TomcatServletWebServerFactory.DEFAULT_PROTOCOL);
        connector.setPort(standalonePort);
        factory.addAdditionalTomcatConnectors(connector);
        log.info("[DualPortTomcat] Mounted standalone AI Assistant connector on http://localhost:{} (primary port: {})",
                standalonePort, primaryPort);
    }

    private static boolean isPortAvailable(int port) {
        try (ServerSocket socket = new ServerSocket()) {
            socket.setReuseAddress(true);
            socket.bind(new InetSocketAddress(port));
            return true;
        } catch (IOException ex) {
            return false;
        }
    }
}
