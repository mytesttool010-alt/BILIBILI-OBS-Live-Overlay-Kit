package com.obs.overlay.ai;

import com.obs.overlay.ai.security.CryptoService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;

import static org.junit.jupiter.api.Assertions.*;

class CryptoServiceTest {

    private static final String HEX_64_SECRET =
            "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

    @Test
    @DisplayName("AES-256-GCM 加密输出标准 v1:iv:tag:cipher Base64 格式并可无损还原")
    void encryptAndDecryptRoundTripWithStandardV1Format() {
        CryptoService crypto = new CryptoService(HEX_64_SECRET);
        String apiKey = "sk-proj-test-9876543210-secretKey";

        CryptoService.EncryptResult enc1 = crypto.encryptApiKey(apiKey);
        CryptoService.EncryptResult enc2 = crypto.encryptApiKey(apiKey);

        assertFalse(enc1.usedFallbackKey());
        assertNull(enc1.warning());
        assertNotEquals(enc1.ciphertext(), enc2.ciphertext(), "每次加密必须使用不同的 12 字节随机 IV");

        assertTrue(enc1.ciphertext().startsWith("v1:"));
        String[] parts = enc1.ciphertext().split(":", -1);
        assertEquals(4, parts.length, "密文应为 v1:<iv_b64>:<tag_b64>:<cipher_b64>");
        assertEquals(12, Base64.getDecoder().decode(parts[1]).length, "GCM IV 必须为 12 字节");
        assertEquals(16, Base64.getDecoder().decode(parts[2]).length, "GCM AuthTag 必须为 16 字节");

        assertEquals(apiKey, crypto.decryptApiKey(enc1.ciphertext()));
        assertEquals(apiKey, crypto.decryptApiKey(enc2.ciphertext()));
    }

    @Test
    @DisplayName("支持任意字符串口令（SHA-256 派生 256-bit 密钥）并拒绝错误密钥解密")
    void passphraseSecretAndWrongSecretRejection() {
        CryptoService crypto = new CryptoService("my-strong-studio-passphrase-2026");
        CryptoService otherCrypto = new CryptoService("completely-different-passphrase");

        CryptoService.EncryptResult enc = crypto.encryptApiKey("sk-ant-api03-abcdefg12345");
        assertEquals("sk-ant-api03-abcdefg12345", crypto.decryptApiKey(enc.ciphertext()));

        assertThrows(IllegalArgumentException.class, () -> otherCrypto.decryptApiKey(enc.ciphertext()));
    }

    @Test
    @DisplayName("向下兼容旧版 TypeScript enc:v1:<iv_hex>:<tag_hex>:<cipher_hex> 密文解密")
    void decryptsLegacyHexFormatCompatibleWithTypeScript() throws Exception {
        CryptoService crypto = new CryptoService(HEX_64_SECRET);
        String plaintext = "sk-deepseek-legacy-compat-key-8848";

        byte[] keyBytes = HexFormat.of().parseHex(HEX_64_SECRET);
        byte[] iv = new byte[12];
        new SecureRandom().nextBytes(iv);

        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(keyBytes, "AES"), new GCMParameterSpec(128, iv));
        byte[] combined = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
        byte[] cipherBytes = Arrays.copyOfRange(combined, 0, combined.length - 16);
        byte[] tagBytes = Arrays.copyOfRange(combined, combined.length - 16, combined.length);

        HexFormat hex = HexFormat.of();
        String legacyCiphertext = "enc:v1:"
                + hex.formatHex(iv) + ":"
                + hex.formatHex(tagBytes) + ":"
                + hex.formatHex(cipherBytes);

        assertEquals(plaintext, crypto.decryptApiKey(legacyCiphertext));
    }

    @Test
    @DisplayName("篡改密文或 AuthTag 时 GCM 认证必然抛出异常")
    void rejectsTamperedCiphertextOrAuthTag() {
        CryptoService crypto = new CryptoService(HEX_64_SECRET);
        CryptoService.EncryptResult enc = crypto.encryptApiKey("AIzaSyD-gemini-test-key-0001");
        String[] parts = enc.ciphertext().split(":", -1);

        // 篡改密文最后一字节
        byte[] cipherBytes = Base64.getDecoder().decode(parts[3]);
        cipherBytes[cipherBytes.length - 1] ^= 0x01;
        String tamperedCipher = "v1:" + parts[1] + ":" + parts[2] + ":" + Base64.getEncoder().encodeToString(cipherBytes);
        assertThrows(IllegalArgumentException.class, () -> crypto.decryptApiKey(tamperedCipher));

        // 篡改 AuthTag 第一字节
        byte[] tagBytes = Base64.getDecoder().decode(parts[2]);
        tagBytes[0] ^= (byte) 0xFF;
        String tamperedTag = "v1:" + parts[1] + ":" + Base64.getEncoder().encodeToString(tagBytes) + ":" + parts[3];
        assertThrows(IllegalArgumentException.class, () -> crypto.decryptApiKey(tamperedTag));
    }

    @Test
    @DisplayName("未配置密钥时输出安全告警并使用本地回退密钥正常加解密")
    void fallbackKeyEmitsWarningAndRoundTrips() {
        CryptoService crypto = new CryptoService("", "https://example.supabase.co");
        CryptoService.EncryptResult enc = crypto.encryptApiKey("sk-fallback-test-key-9999");

        assertTrue(enc.usedFallbackKey());
        assertNotNull(enc.warning());
        assertTrue(enc.ciphertext().startsWith("v1-fallback:"));
        assertEquals("sk-fallback-test-key-9999", crypto.decryptApiKey(enc.ciphertext()));
    }

    @Test
    @DisplayName("maskApiKeyHint 正确生成脱敏前缀与末四位后缀")
    void masksApiKeyHintsCorrectly() {
        assertEquals("", CryptoService.maskApiKeyHint(""));
        assertEquals("", CryptoService.maskApiKeyHint(null));
        assertEquals("****", CryptoService.maskApiKeyHint("1234"));
        assertEquals("ab...ef", CryptoService.maskApiKeyHint("abcdef"));
        assertEquals("sk-...9a2f", CryptoService.maskApiKeyHint("sk-proj-12345678909a2f"));
        assertEquals("AIz...0001", CryptoService.maskApiKeyHint("AIzaSyD1234567890001"));
    }
}
