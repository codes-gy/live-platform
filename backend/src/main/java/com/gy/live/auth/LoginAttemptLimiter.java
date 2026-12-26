package com.gy.live.auth;

import com.gy.live.global.config.LimitProperties;
import com.gy.live.global.error.ErrorCode;
import com.gy.live.global.ratelimit.RateLimiter;
import com.gy.live.global.ratelimit.RateLimiter.Limit;
import org.springframework.stereotype.Component;

/**
 * 로그인 실패 제한. 계정과 접속 IP를 따로 센다.
 * 비밀번호를 확인하기 전에 실패로 먼저 세고 성공하면 되돌린다. 그래야 동시에 보내도 한도만큼만 확인한다.
 */
@Component
class LoginAttemptLimiter {

	private final RateLimiter limiter;
	private final LimitProperties limits;

	LoginAttemptLimiter(RateLimiter limiter, LimitProperties limits) {
		this.limiter = limiter;
		this.limits = limits;
	}

	/** 한도에 닿았으면 429. 비밀번호가 맞는지는 알려 주지 않는다. */
	void begin(String email, String clientIp) {
		limiter.acquire(ErrorCode.TOO_MANY_LOGIN_ATTEMPTS, account(email), ip(clientIp));
	}

	/** 계정 기록은 지운다. IP는 이번 시도만 되돌린다(자기 계정으로 로그인해 IP 기록을 지우는 우회를 막는다). */
	void succeeded(String email, String clientIp) {
		limiter.reset(account(email));
		limiter.release(ip(clientIp));
	}

	/** 비밀번호와 상관없는 오류(DB 등)는 실패로 세지 않는다. */
	void cancelled(String email, String clientIp) {
		limiter.release(account(email));
		limiter.release(ip(clientIp));
	}

	private Limit account(String email) {
		return Limit.of("login-account", email, limits.loginAccount());
	}

	private Limit ip(String clientIp) {
		return Limit.of("login-ip", clientIp, limits.loginIp());
	}
}
