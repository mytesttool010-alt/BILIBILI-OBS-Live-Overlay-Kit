'use client';

import { useState } from 'react';
import { getSupabaseBrowserClient } from '@/lib/supabase-browser';

interface AuthModalProps {
  open: boolean;
  onClose: () => void;
  onAuthenticated: () => void;
}

export function AuthModal({ open, onClose, onAuthenticated }: AuthModalProps) {
  const [mode, setMode] = useState<'login' | 'register'>('login');
  const [email, setEmail] = useState('');
  const [password, setPassword] = useState('');
  const [confirmPassword, setConfirmPassword] = useState('');
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [notice, setNotice] = useState<string | null>(null);

  if (!open) return null;

  const handleSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    setError(null);
    setNotice(null);

    const trimmedEmail = email.trim();
    if (!trimmedEmail || !trimmedEmail.includes('@')) {
      setError('请输入有效的电子邮箱地址。');
      return;
    }
    if (password.length < 6) {
      setError('密码长度至少需要 6 位字符。');
      return;
    }
    if (mode === 'register' && password !== confirmPassword) {
      setError('两次输入的密码不一致，请核对。');
      return;
    }

    setLoading(true);
    try {
      const supabase = getSupabaseBrowserClient();

      if (mode === 'login') {
        const { error: signInError } = await supabase.auth.signInWithPassword({
          email: trimmedEmail,
          password,
        });
        if (signInError) {
          if (signInError.message.toLowerCase().includes('email not confirmed')) {
            setError('该邮箱尚未完成验证，请先到邮箱点击 Supabase 验证链接后再登录。');
          } else if (signInError.message.toLowerCase().includes('invalid login')) {
            setError('邮箱或密码错误，请重新检查。');
          } else {
            setError(signInError.message);
          }
          return;
        }
        onAuthenticated();
        onClose();
      } else {
        const { data, error: signUpError } = await supabase.auth.signUp({
          email: trimmedEmail,
          password,
        });
        if (signUpError) {
          setError(signUpError.message);
          return;
        }
        if (data.session) {
          onAuthenticated();
          onClose();
        } else {
          setNotice(
            '注册成功！Supabase 已向您的邮箱发送确认邮件，请点击邮件中的验证链接后切换至「登录」使用。'
          );
          setMode('login');
          setConfirmPassword('');
        }
      }
    } catch (err) {
      setError(err instanceof Error ? err.message : '认证请求失败，请检查网络连接。');
    } finally {
      setLoading(false);
    }
  };

  return (
    <div className="overlay-backdrop" role="dialog" aria-modal="true" aria-label="账号登录与注册">
      <div className="modal-panel">
        <div className="panel-head">
          <h2>{mode === 'login' ? '登录 OBS AI 助手' : '注册新账号'}</h2>
          <button type="button" className="btn btn--ghost btn--xs" onClick={onClose}>
            ✕
          </button>
        </div>

        <div className="panel-body">
          <div className="tabs-inline">
            <button
              type="button"
              className={`tab-btn ${mode === 'login' ? 'is-active' : ''}`}
              onClick={() => {
                setMode('login');
                setError(null);
              }}
            >
              账号登录
            </button>
            <button
              type="button"
              className={`tab-btn ${mode === 'register' ? 'is-active' : ''}`}
              onClick={() => {
                setMode('register');
                setError(null);
                setNotice(null);
              }}
            >
              邮箱注册
            </button>
          </div>

          {error && <div className="alert alert--error">{error}</div>}
          {notice && <div className="alert alert--success">{notice}</div>}

          <form onSubmit={handleSubmit}>
            <label className="field">
              <span className="field__label">邮箱地址</span>
              <input
                className="input"
                type="email"
                required
                autoComplete="email"
                placeholder="streamer@example.com"
                value={email}
                onChange={(e) => setEmail(e.target.value)}
              />
            </label>

            <label className="field">
              <span className="field__label">密码（至少 6 位）</span>
              <input
                className="input"
                type="password"
                required
                minLength={6}
                autoComplete={mode === 'login' ? 'current-password' : 'new-password'}
                placeholder="请输入密码"
                value={password}
                onChange={(e) => setPassword(e.target.value)}
              />
            </label>

            {mode === 'register' && (
              <label className="field">
                <span className="field__label">确认密码</span>
                <input
                  className="input"
                  type="password"
                  required
                  minLength={6}
                  autoComplete="new-password"
                  placeholder="再次输入密码"
                  value={confirmPassword}
                  onChange={(e) => setConfirmPassword(e.target.value)}
                />
              </label>
            )}

            <button
              type="submit"
              className="btn btn--primary btn--block"
              disabled={loading}
            >
              {loading
                ? '处理中...'
                : mode === 'login'
                  ? '立即登录'
                  : '创建账号'}
            </button>
          </form>

          <p className="field__hint" style={{ marginTop: 10 }}>
            个人模型 API Key 经服务端 AES-256-GCM 加密后存入 Supabase，并受 Postgres RLS（auth.uid()）严格隔离保护。
          </p>
        </div>
      </div>
    </div>
  );
}
