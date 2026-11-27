import crypto from 'node:crypto';

const ALGORITHM = 'aes-256-gcm';
const IV_LENGTH = 12;
const PREFIX_PRIMARY = 'enc:v1:';
const PREFIX_FALLBACK = 'enc:v1-fallback:';

let fallbackWarned = false;

export interface EncryptResult {
  ciphertext: string;
  usedFallbackKey: boolean;
  warning?: string;
}

function deriveKey(rawSecret: string): Buffer {
  const trimmed = rawSecret.trim();
  if (/^[0-9a-fA-F]{64}$/.test(trimmed)) {
    return Buffer.from(trimmed, 'hex');
  }
  return crypto.createHash('sha256').update(trimmed, 'utf8').digest();
}

function deriveFallbackKey(): Buffer {
  const seed = [
    process.env.NEXT_PUBLIC_SUPABASE_URL || 'obs-live-overlay-kit',
    'ai-assistant-local-fallback-v1',
    process.cwd(),
  ].join('|');
  return crypto.createHash('sha256').update(seed, 'utf8').digest();
}

function resolveSecret(overrideSecret?: string): {
  key: Buffer;
  usedFallbackKey: boolean;
  warning?: string;
} {
  const candidate =
    overrideSecret !== undefined
      ? overrideSecret
      : process.env.CONFIG_ENCRYPTION_SECRET;

  if (candidate && candidate.trim().length > 0) {
    return { key: deriveKey(candidate), usedFallbackKey: false };
  }

  const warning =
    '[Security Warning] CONFIG_ENCRYPTION_SECRET is not set. Falling back to a local derived AES-256-GCM key. Please configure CONFIG_ENCRYPTION_SECRET in ai-assistant/.env.local for portable and strong encryption.';

  if (!fallbackWarned) {
    fallbackWarned = true;
    console.warn(warning);
  }

  return {
    key: deriveFallbackKey(),
    usedFallbackKey: true,
    warning,
  };
}

/**
 * Encrypts a sensitive API key with AES-256-GCM.
 * Never persists plaintext even when CONFIG_ENCRYPTION_SECRET is unset (uses explicit warning + fallback key).
 */
export function encryptApiKey(
  plaintext: string,
  overrideSecret?: string
): EncryptResult {
  const normalized = plaintext.trim();
  if (!normalized) {
    throw new Error('API key cannot be empty');
  }

  const { key, usedFallbackKey, warning } = resolveSecret(overrideSecret);
  const iv = crypto.randomBytes(IV_LENGTH);
  const cipher = crypto.createCipheriv(ALGORITHM, key, iv);
  const encrypted = Buffer.concat([
    cipher.update(normalized, 'utf8'),
    cipher.final(),
  ]);
  const authTag = cipher.getAuthTag();

  const prefix = usedFallbackKey ? PREFIX_FALLBACK : PREFIX_PRIMARY;
  const ciphertext = `${prefix}${iv.toString('hex')}:${authTag.toString('hex')}:${encrypted.toString('hex')}`;

  return {
    ciphertext,
    usedFallbackKey,
    warning,
  };
}

/**
 * Decrypts a ciphertext created by encryptApiKey.
 */
export function decryptApiKey(
  ciphertext: string,
  overrideSecret?: string
): string {
  if (!ciphertext || typeof ciphertext !== 'string') {
    throw new Error('Encrypted API key is missing');
  }

  let isFallbackPayload = false;
  let payload = '';

  if (ciphertext.startsWith(PREFIX_PRIMARY)) {
    payload = ciphertext.slice(PREFIX_PRIMARY.length);
  } else if (ciphertext.startsWith(PREFIX_FALLBACK)) {
    isFallbackPayload = true;
    payload = ciphertext.slice(PREFIX_FALLBACK.length);
  } else {
    throw new Error('Unsupported encrypted API key format');
  }

  const parts = payload.split(':');
  if (parts.length !== 3) {
    throw new Error('Malformed encrypted API key payload');
  }

  const [ivHex, tagHex, dataHex] = parts;
  const iv = Buffer.from(ivHex, 'hex');
  const authTag = Buffer.from(tagHex, 'hex');
  const encryptedData = Buffer.from(dataHex, 'hex');

  const key = isFallbackPayload
    ? deriveFallbackKey()
    : resolveSecret(overrideSecret).key;

  try {
    const decipher = crypto.createDecipheriv(ALGORITHM, key, iv);
    decipher.setAuthTag(authTag);
    const decrypted = Buffer.concat([
      decipher.update(encryptedData),
      decipher.final(),
    ]);
    return decrypted.toString('utf8');
  } catch {
    throw new Error(
      'Failed to decrypt stored API key. Please verify CONFIG_ENCRYPTION_SECRET or re-save your API key.'
    );
  }
}

/**
 * Produces a non-sensitive masked display hint such as "sk-...9a2f".
 */
export function maskApiKey(rawKey: string): string {
  const trimmed = (rawKey || '').trim();
  if (!trimmed) {
    return '';
  }
  if (trimmed.length <= 4) {
    return '****';
  }
  if (trimmed.length <= 9) {
    return `${trimmed.slice(0, 2)}...${trimmed.slice(-2)}`;
  }

  const dashIdx = trimmed.indexOf('-');
  const prefix =
    dashIdx > 0 && dashIdx <= 4 ? trimmed.slice(0, dashIdx + 1) : trimmed.slice(0, 3);
  const suffix = trimmed.slice(-4);
  return `${prefix}...${suffix}`;
}

export function resetFallbackWarningForTests(): void {
  fallbackWarned = false;
}
