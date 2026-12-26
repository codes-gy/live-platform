package com.gy.live.global.ratelimit;

import com.gy.live.global.error.BusinessException;
import com.gy.live.global.error.ErrorCode;
import java.time.Duration;

/** 요청 제한 초과(429). 언제 다시 되는지를 Retry-After와 안내 문구로 알려 준다. */
public class RateLimitedException extends BusinessException {

	private final long retryAfterSeconds;

	public RateLimitedException(ErrorCode errorCode, Duration retryAfter) {
		super(errorCode);
		this.retryAfterSeconds = Math.max(1, Math.ceilDiv(retryAfter.toMillis(), 1000L));
	}

	public long retryAfterSeconds() {
		return retryAfterSeconds;
	}

	public String userMessage() {
		String wait = retryAfterSeconds < 60 ? retryAfterSeconds + "초" : Math.ceilDiv(retryAfterSeconds, 60L) + "분";
		return errorCode().message() + " " + wait + " 뒤에 다시 시도해 주세요.";
	}
}
