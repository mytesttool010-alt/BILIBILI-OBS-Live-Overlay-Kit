package com.obs.overlay.controller;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class StaticAssetsHotReloadTest {

    @Autowired
    private MockMvc mockMvc;

    @Test
    @DisplayName("本地 lottie.min.js 可直接访问，且新拖入开发态目录的中文+空格 PNG 文件无需重启即可热访问并被扫描")
    void localLottieAndHotReloadedChineseSpaceAssetWorkEndToEnd() throws Exception {
        mockMvc.perform(get("/js/vendor/lottie.min.js"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("loadAnimation")));

        Path devPkDir = Path.of("src", "main", "resources", "static", "assets", "pk");
        Files.createDirectories(devPkDir);
        Path tempHotFile = devPkDir.resolve("测试热加载 1_00000.png");
        byte[] dummyPng = new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A};

        Files.write(tempHotFile, dummyPng);
        try {
            // 1. 扫描接口应即时发现并输出 RFC-3986 编码 URL
            mockMvc.perform(get("/api/overlay/pk-assets"))
                    .andExpect(status().isOk())
                    .andExpect(content().string(containsString("%E6%B5%8B%E8%AF%95%E7%83%AD%E5%8A%A0%E8%BD%BD%201_00000.png")));

            // 2. /assets/** 热加载映射应无需重新编译 target/classes 即返回 HTTP 200
            mockMvc.perform(get(URI.create("/assets/pk/%E6%B5%8B%E8%AF%95%E7%83%AD%E5%8A%A0%E8%BD%BD%201_00000.png")))
                    .andExpect(status().isOk())
                    .andExpect(content().bytes(dummyPng));
        } finally {
            Files.deleteIfExists(tempHotFile);
        }
    }
}
