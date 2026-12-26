package com.gy.live.global.ratelimit;

import com.gy.live.global.config.LimitProperties;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletRequestWrapper;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.springframework.stereotype.Component;

/**
 * 요청 제한에 쓰는 접속 IP.
 *
 * <p>request.getRemoteAddr()은 쓰지 않는다. forward-headers-strategy=framework에서는 X-Forwarded-For의 첫 값이라
 * 요청하는 쪽이 마음대로 적을 수 있다. 프록시는 자기가 본 주소를 끝에 붙이므로, 앞에 있는 프록시 수만큼
 * 오른쪽에서 센 값이 가장 바깥 프록시가 직접 본 주소다.
 */
@Component
public class ClientIp {

	private final int trustedProxies;

	public ClientIp(LimitProperties limits) {
		this.trustedProxies = limits.trustedProxies();
	}

	public String of(HttpServletRequest request) {
		// ForwardedHeaderFilter가 감싸며 헤더를 숨기므로 원래 요청에서 읽는다
		ServletRequest raw = request;
		while (raw instanceof ServletRequestWrapper wrapper) {
			raw = wrapper.getRequest();
		}
		List<String> chain = Collections.list(((HttpServletRequest) raw).getHeaders("X-Forwarded-For")).stream()
				.flatMap(value -> Arrays.stream(value.split(",")))
				.map(String::strip)
				.filter(value -> !value.isEmpty())
				.toList();
		if (trustedProxies == 0 || chain.isEmpty()) {
			return raw.getRemoteAddr();
		}
		return chain.get(Math.max(0, chain.size() - trustedProxies));
	}
}
