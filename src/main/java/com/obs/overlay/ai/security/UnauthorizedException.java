package com.obs.overlay.ai.security;

/**
 * 未携带有效 Supabase Bearer JWT 时抛出的 401 鉴权异常。
 */
public class UnauthorizedException extends RuntimeException {

    public UnauthorizedException(String message) {
        super(message);
    }
}
