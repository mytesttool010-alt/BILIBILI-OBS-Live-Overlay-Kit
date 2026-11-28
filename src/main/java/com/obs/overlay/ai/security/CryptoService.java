package com.obs.overlay.ai.security;

import com.obs.overlay.ai.config.AiEnvLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * AES-256-GCM 密钥加解密与脱敏服务。
 *
 * <p>加密输出标准格式为 {@code v1:<iv_base64>:<tag_base64>:<ciphertext_base64>}
 * （12 字节随机 IV + 16 字节 GCM AuthTag），同时在解密阶段向下兼容历史 TypeScript 版本的
 * {@code enc:v1:<iv_hex>:<tag_hex>:<ciphertext_hex>} 密文格式。
 */
@Service
public class CryptoService {

    private static final Logger log = LoggerFactory.getLogger(CryptoService.class);

    private static final String AES_GCM = "AES/GCM/NoPadding";
    private static final int IV_LENGTH = 12;
    private static final int TAG_LENGTH_BYTES = 16;
    private static final int TAG_LENGTH_BITS = TAG_LENGTH_BYTES * 8;

    private static final String PREFIX_V1 = "v1:";
    private static final String PREFIX_V1_FALLBACK = "v1-fallback:";
    private static final String LEGACY_PREFIX_V1 = "enc:v1:";
    private static final String LEGACY_PREFIX_V1_FALLBACK = "enc:v1-fallback:";

    private final SecureRandom secureRandom = new SecureRandom();
    private final AtomicBoolean fallbackWarned = new AtomicBoolean(false);
    private final String configuredSecret;
    private final String fallbackSeedUrl;

    public record EncryptResult(String ciphertext, boolean usedFallbackKey, String warning) {
    }

    @Autowired
    public CryptoService(AiEnvLoader envLoader) {
        this(
                envLoader == null ? "" : envLoader.getConfigEncryptionSecret(),
                envLoader == null ? "" : envLoader.getSupabaseUrl()
        );
    }

    public CryptoService(String configuredSecret) {
        this(configuredSecret, "obs-live-overlay-kit");
    }

    public CryptoService(String configuredSecret, String fallbackSeedUrl) {
        this.configuredSecret = configuredSecret == null ? "" : configuredSecret.trim();
        this.fallbackSeedUrl = (fallbackSeedUrl == null || fallbackSeedUrl.isBlank())
                ? "obs-live-overlay-kit"
                : fallbackSeedUrl.trim();
    }

    /**
     * 使用默认配置的 {@code CONFIG_ENCRYPTION_SECRET} 对 API Key 进行 AES-256-GCM 加密。
     */
    public EncryptResult encryptApiKey(String plaintext) {
        return encryptApiKey(plaintext, this.configuredSecret);
    }

    /**
     * 使用指定密钥（可为空以触发显式告警与安全回退密钥）进行 AES-256-GCM 加密。
     */
    public EncryptResult encryptApiKey(String plaintext, String overrideSecret) {
        if (plaintext == null || plaintext.trim().isEmpty()) {
            throw new IllegalArgumentException("API key cannot be empty");
        }
        String normalized = plaintext.trim();
        ResolvedKey resolved = resolveKey(overrideSecret);

        try {
            byte[] iv = new byte[IV_LENGTH];
            secureRandom.nextBytes(iv);

            Cipher cipher = Cipher.getInstance(AES_GCM);
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(resolved.keyBytes(), "AES"), new GCMParameterSpec(TAG_LENGTH_BITS, iv));
            byte[] combined = cipher.doFinal(normalized.getBytes(StandardCharsets.UTF_8));

            int cipherLen = combined.length - TAG_LENGTH_BYTES;
            byte[] cipherBytes = Arrays.copyOfRange(combined, 0, cipherLen);
            byte[] tagBytes = Arrays.copyOfRange(combined, cipherLen, combined.length);

            Base64.Encoder b64 = Base64.getEncoder();
            String prefix = resolved.usedFallbackKey() ? PREFIX_V1_FALLBACK : PREFIX_V1;
            String encoded = prefix
                    + b64.encodeToString(iv) + ":"
                    + b64.encodeToString(tagBytes) + ":"
                    + b64.encodeToString(cipherBytes);

            return new EncryptResult(encoded, resolved.usedFallbackKey(), resolved.warning());
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to encrypt API key", ex);
        }
    }

    /**
     * 解密由 {@link #encryptApiKey} 或旧版 TS Crypto 生成的 AES-256-GCM 密文。
     */
    public String decryptApiKey(String ciphertext) {
        return decryptApiKey(ciphertext, this.configuredSecret);
    }

    public String decryptApiKey(String ciphertext, String overrideSecret) {
        if (ciphertext == null || ciphertext.isBlank()) {
            throw new IllegalArgumentException("Encrypted API key is missing");
        }

        boolean isFallback = false;
        boolean isHexFormat = false;
        String payload;

        if (ciphertext.startsWith(PREFIX_V1)) {
            payload = ciphertext.substring(PREFIX_V1.length());
        } else if (ciphertext.startsWith(PREFIX_V1_FALLBACK)) {
            isFallback = true;
            payload = ciphertext.substring(PREFIX_V1_FALLBACK.length());
        } else if (ciphertext.startsWith(LEGACY_PREFIX_V1)) {
            isHexFormat = true;
            payload = ciphertext.substring(LEGACY_PREFIX_V1.length());
        } else if (ciphertext.startsWith(LEGACY_PREFIX_V1_FALLBACK)) {
            isFallback = true;
            isHexFormat = true;
            payload = ciphertext.substring(LEGACY_PREFIX_V1_FALLBACK.length());
        } else {
            throw new IllegalArgumentException("Unsupported encrypted API key format");
        }

        String[] parts = payload.split(":", -1);
        if (parts.length != 3) {
            throw new IllegalArgumentException("Malformed encrypted API key payload");
        }

        byte[] iv;
        byte[] tag;
        byte[] cipherBytes;
        try {
            if (isHexFormat) {
                HexFormat hex = HexFormat.of();
                iv = hex.parseHex(parts[0]);
                tag = hex.parseHex(parts[1]);
                cipherBytes = hex.parseHex(parts[2]);
            } else {
                Base64.Decoder b64 = Base64.getDecoder();
                iv = b64.decode(parts[0]);
                tag = b64.decode(parts[1]);
                cipherBytes = b64.decode(parts[2]);
            }
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("Malformed encrypted API key encoding", ex);
        }

        if (iv.length != IV_LENGTH || tag.length != TAG_LENGTH_BYTES) {
            throw new IllegalArgumentException("Invalid IV or AuthTag length in encrypted API key");
        }

        byte[] keyBytes = isFallback ? deriveFallbackKey() : resolveKey(overrideSecret).keyBytes();

        try {
            byte[] combined = new byte[cipherBytes.length + tag.length];
            System.arraycopy(cipherBytes, 0, combined, 0, cipherBytes.length);
            System.arraycopy(tag, 0, combined, cipherBytes.length, tag.length);

            Cipher cipher = Cipher.getInstance(AES_GCM);
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(keyBytes, "AES"), new GCMParameterSpec(TAG_LENGTH_BITS, iv));
            byte[] plain = cipher.doFinal(combined);
            return new String(plain, StandardCharsets.UTF_8);
        } catch (Exception ex) {
            throw new IllegalArgumentException(
                    "Failed to decrypt stored API key. Please verify CONFIG_ENCRYPTION_SECRET or re-save your API key.",
                    ex
            );
        }
    }

    /**
     * 生成脱敏展示后缀，例如 {@code sk-proj-12345678909a2f} → {@code sk-...9a2f}。
     */
    public static String maskApiKeyHint(String rawKey) {
        String trimmed = rawKey == null ? "" : rawKey.trim();
        if (trimmed.isEmpty()) {
            return "";
        }
        if (trimmed.length() <= 4) {
            return "****";
        }
        if (trimmed.length() <= 9) {
            return trimmed.substring(0, 2) + "..." + trimmed.substring(trimmed.length() - 2);
        }
        int dashIdx = trimmed.indexOf('-');
        String prefix = (dashIdx > 0 && dashIdx <= 4)
                ? trimmed.substring(0, dashIdx + 1)
                : trimmed.substring(0, 3);
        String suffix = trimmed.substring(trimmed.length() - 4);
        return prefix + "..." + suffix;
    }

    private ResolvedKey resolveKey(String rawSecret) {
        if (rawSecret != null && !rawSecret.trim().isEmpty()) {
            return new ResolvedKey(deriveKey(rawSecret.trim()), false, null);
        }
        String warning = "[Security Warning] CONFIG_ENCRYPTION_SECRET is not set. Falling back to a local derived AES-256-GCM key. "
                + "Please configure CONFIG_ENCRYPTION_SECRET in .env.local or application.yml.";
        if (fallbackWarned.compareAndSet(false, true)) {
            log.warn(warning);
        }
        return new ResolvedKey(deriveFallbackKey(), true, warning);
    }

    private static byte[] deriveKey(String secret) {
        if (secret.matches("^[0-9a-fA-F]{64}$")) {
            return HexFormat.of().parseHex(secret);
        }
        return sha256(secret);
    }

    private byte[] deriveFallbackKey() {
        String seed = fallbackSeedUrl + "|ai-assistant-local-fallback-v1|" + Path.of("").toAbsolutePath().normalize();
        return sha256(seed);
    }

    private static byte[] sha256(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return md.digest(input.getBytes(StandardCharsets.UTF_8));
        } catch (Exception ex) {
            throw new IllegalStateException("SHA-256 not available", ex);
        }
    }

    private record ResolvedKey(byte[] keyBytes, boolean usedFallbackKey, String warning) {
    }
}
