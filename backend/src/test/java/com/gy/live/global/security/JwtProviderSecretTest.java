package com.gy.live.global.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.gy.live.global.config.AppProperties;
import java.time.Duration;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

/** 운영에서 저장소에 공개된 개발용 JWT 비밀키로 뜨지 않는지(Docker 없이 도는 단위 테스트). */
class JwtProviderSecretTest {

	static final String DEV_DEFAULT = "local-dev-secret-change-me-local-dev-secret-change-me";
	static final String RANDOM = "q8Zr3mX0vT7bK2nW5yH9cL4pF6sD1gJ0aE8uR2iO";

	private static AppProperties props(String secret, boolean cookieSecure) {
		// 생성자 대신 목: AppProperties에 설정 묶음이 늘어도(열린 PR #72의 login · commentStream 등) 이 테스트는 그대로 둔다
		AppProperties props = mock(AppProperties.class);
		when(props.jwt()).thenReturn(new AppProperties.Jwt(secret, Duration.ofHours(1)));
		when(props.cookie()).thenReturn(new AppProperties.Cookie(cookieSecure));
		return props;
	}

	@Test
	@DisplayName("운영(COOKIE_SECURE=true)인데 개발용 기본 비밀키면 기동을 막는다")
	void defaultSecretRejectedWhenCookieSecure() {
		assertThatThrownBy(() -> new JwtProvider(props(DEV_DEFAULT, true), new MockEnvironment()))
				.isInstanceOf(IllegalStateException.class)
				.hasMessageContaining("JWT_SECRET");
	}

	@Test
	@DisplayName("prod 프로필인데 개발용 기본 비밀키면 기동을 막는다")
	void defaultSecretRejectedInProdProfile() {
		MockEnvironment env = new MockEnvironment();
		env.setActiveProfiles("prod");
		assertThatThrownBy(() -> new JwtProvider(props(DEV_DEFAULT, false), env))
				.isInstanceOf(IllegalStateException.class);
	}

	@Test
	@DisplayName("비밀키가 비었거나 32바이트보다 짧으면 어디서든 기동을 막는다")
	void blankOrShortSecretRejected() {
		assertThatThrownBy(() -> new JwtProvider(props("", false), new MockEnvironment()))
				.isInstanceOf(IllegalStateException.class).hasMessageContaining("JWT_SECRET");
		assertThatThrownBy(() -> new JwtProvider(props(null, false), new MockEnvironment()))
				.isInstanceOf(IllegalStateException.class).hasMessageContaining("JWT_SECRET");
		assertThatThrownBy(() -> new JwtProvider(props("too-short", false), new MockEnvironment()))
				.isInstanceOf(IllegalStateException.class).hasMessageContaining("JWT_SECRET");
	}

	@Test
	@DisplayName("로컬 개발(COOKIE_SECURE=false, 프로필 없음)은 기본값으로도 뜨고, 운영은 무작위 값이면 뜬다")
	void allowedCases() {
		assertThatCode(() -> new JwtProvider(props(DEV_DEFAULT, false), new MockEnvironment()))
				.doesNotThrowAnyException();
		JwtProvider prod = new JwtProvider(props(RANDOM, true), new MockEnvironment());
		String token = prod.issue(new LoginUser(7L, "닉"));
		assertThat(prod.parse(token)).hasValueSatisfying(u -> assertThat(u.id()).isEqualTo(7L));
	}
}
