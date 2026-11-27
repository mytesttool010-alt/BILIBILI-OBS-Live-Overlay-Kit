import { describe, expect, it, vi } from 'vitest';
import {
  decryptApiKey,
  encryptApiKey,
  maskApiKey,
  resetFallbackWarningForTests,
} from '@/lib/crypto';

describe('crypto: API key AES-256-GCM encryption & masking', () => {
  const hexSecret =
    '0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef';

  it('encrypts and decrypts round-trip with 64-char hex secret using random IVs', () => {
    const rawKey = 'sk-proj-test-key-12345678909a2f';
    const first = encryptApiKey(rawKey, hexSecret);
    const second = encryptApiKey(rawKey, hexSecret);

    expect(first.usedFallbackKey).toBe(false);
    expect(first.warning).toBeUndefined();
    expect(first.ciphertext.startsWith('enc:v1:')).toBe(true);
    expect(first.ciphertext).not.toContain(rawKey);
    expect(first.ciphertext).not.toBe(second.ciphertext);

    expect(decryptApiKey(first.ciphertext, hexSecret)).toBe(rawKey);
    expect(decryptApiKey(second.ciphertext, hexSecret)).toBe(rawKey);
  });

  it('supports arbitrary passphrase secrets via SHA-256 key derivation', () => {
    const rawKey = 'AIzaSy-gemini-secret-key-xyz9';
    const res = encryptApiKey(rawKey, 'my-custom-passphrase-secret');
    expect(decryptApiKey(res.ciphertext, 'my-custom-passphrase-secret')).toBe(
      rawKey
    );
  });

  it('fails decryption cleanly when secret mismatches or ciphertext is tampered', () => {
    const res = encryptApiKey('sk-ant-api03-abcdef9999', hexSecret);
    const wrongSecret =
      'ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff';

    expect(() => decryptApiKey(res.ciphertext, wrongSecret)).toThrow(
      /Failed to decrypt/i
    );

    const tampered = `${res.ciphertext.slice(0, -2)}00`;
    expect(() => decryptApiKey(tampered, hexSecret)).toThrow(/Failed to decrypt/i);
  });

  it('emits explicit warning and uses fallback AES-256-GCM encryption when secret is missing', () => {
    resetFallbackWarningForTests();
    const warnSpy = vi.spyOn(console, 'warn').mockImplementation(() => {});

    try {
      const rawKey = 'sk-deepseek-fallback-test-7788';
      const encrypted = encryptApiKey(rawKey, '');

      expect(encrypted.usedFallbackKey).toBe(true);
      expect(encrypted.warning).toContain('CONFIG_ENCRYPTION_SECRET');
      expect(encrypted.ciphertext.startsWith('enc:v1-fallback:')).toBe(true);
      expect(encrypted.ciphertext).not.toContain(rawKey);
      expect(warnSpy).toHaveBeenCalledTimes(1);

      expect(decryptApiKey(encrypted.ciphertext, '')).toBe(rawKey);
    } finally {
      warnSpy.mockRestore();
    }
  });

  it('masks API keys into safe display hints', () => {
    expect(maskApiKey('sk-proj-12345678909a2f')).toBe('sk-...9a2f');
    expect(maskApiKey('sk-ant-api03-xyz9876')).toBe('sk-...9876');
    expect(maskApiKey('AIzaSyD1234567890abcd')).toBe('AIz...abcd');
    expect(maskApiKey('short7')).toBe('sh...t7');
    expect(maskApiKey('1234')).toBe('****');
    expect(maskApiKey('')).toBe('');
  });
});
