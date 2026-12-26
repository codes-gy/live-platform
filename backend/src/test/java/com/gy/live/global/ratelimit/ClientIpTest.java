package com.gy.live.global.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;

import com.gy.live.global.config.LimitProperties;
import com.gy.live.global.config.LimitProperties.Rule;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.filter.ForwardedHeaderFilter;

class ClientIpTest {

	/** 실제 요청처럼 ForwardedHeaderFilter를 지난 뒤의 값을 본다. */
	private static String resolve(int trustedProxies, String... forwardedFor) throws Exception {
		Rule rule = new Rule(1, Duration.ofMinutes(1));
		ClientIp clientIp = new ClientIp(new LimitProperties(trustedProxies, rule, rule, rule, 1));
		MockHttpServletRequest request = new MockHttpServletRequest();
		request.setRemoteAddr("172.16.0.9");
		for (String value : forwardedFor) {
			request.addHeader("X-Forwarded-For", value);
		}
		AtomicReference<String> resolved = new AtomicReference<>();
		new ForwardedHeaderFilter().doFilter(request, new MockHttpServletResponse(),
				(wrapped, response) -> resolved.set(clientIp.of((jakarta.servlet.http.HttpServletRequest) wrapped)));
		return resolved.get();
	}

	@Test
	void 프록시_수만큼_오른쪽에서_센_값을_쓴다() throws Exception {
		// Heroku: 웹 앱 라우터가 본 사용자 주소, API 라우터가 본 웹 앱 주소
		assertThat(resolve(2, "203.0.113.7, 198.51.100.1")).isEqualTo("203.0.113.7");
		assertThat(resolve(1, "203.0.113.7")).isEqualTo("203.0.113.7");
	}

	@Test
	void 요청이_앞에_적은_가짜_주소는_무시한다() throws Exception {
		assertThat(resolve(2, "1.1.1.1, 203.0.113.7, 198.51.100.1")).isEqualTo("203.0.113.7");
		assertThat(resolve(2, "1.1.1.1", "203.0.113.7, 198.51.100.1")).as("헤더가 여러 줄").isEqualTo("203.0.113.7");
	}

	@Test
	void 프록시가_없으면_헤더를_믿지_않고_소켓_주소를_쓴다() throws Exception {
		assertThat(resolve(0, "1.1.1.1")).isEqualTo("172.16.0.9");
		assertThat(resolve(2)).as("헤더 없음").isEqualTo("172.16.0.9");
	}

	@Test
	void 헤더가_프록시_수보다_짧으면_가장_왼쪽_값을_쓴다() throws Exception {
		assertThat(resolve(2, "203.0.113.7")).isEqualTo("203.0.113.7");
	}
}
