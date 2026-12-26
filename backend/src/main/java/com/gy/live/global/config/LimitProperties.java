package com.gy.live.global.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 요청 제한 한도. 근거는 ADR 0013.
 *
 * @param trustedProxies 백엔드 앞에서 X-Forwarded-For 끝에 주소를 하나씩 붙이는 프록시 수. 0이면 헤더를 믿지 않고 소켓 주소를 쓴다
 * @param loginAccount   계정(이메일) 하나의 로그인 실패
 * @param loginIp        접속 IP 하나의 로그인 실패. 같은 IP를 여럿이 쓰므로 계정보다 넉넉해야 한다
 * @param comment        사용자 한 명의 댓글 작성
 * @param streamsPerIp   접속 IP 하나가 동시에 열 수 있는 댓글 스트림(SSE) 수
 */
@ConfigurationProperties(prefix = "app.limit")
public record LimitProperties(int trustedProxies, Rule loginAccount, Rule loginIp, Rule comment, int streamsPerIp) {

	public LimitProperties {
		if (trustedProxies < 0 || streamsPerIp < 1) {
			throw new IllegalArgumentException(
					"app.limit.trusted-proxies는 0 이상, app.limit.streams-per-ip는 1 이상이어야 합니다.");
		}
	}

	/** window 동안 max번까지. 처음 센 때부터 window가 지나면 0부터 다시 센다(고정 창). */
	public record Rule(int max, Duration window) {

		public Rule {
			if (max < 1 || window == null || !window.isPositive()) {
				throw new IllegalArgumentException("app.limit의 max는 1 이상, window는 0보다 커야 합니다.");
			}
		}
	}
}
