package com.obs.overlay;//声明当前 Java 文件所属的包（Package）

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;//导入当前类需要用到的外部类与注解。
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import com.obs.overlay.ai.config.AiProperties;
import com.obs.overlay.config.AppProperties;

@SpringBootApplication
@EnableConfigurationProperties({AppProperties.class, AiProperties.class})
public class ObsOverlayApplication {
    public static void main(String[] args) {
        SpringApplication.run(ObsOverlayApplication.class, args);
    }
}
