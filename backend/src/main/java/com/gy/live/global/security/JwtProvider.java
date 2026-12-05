package com.gy.live.global.security;

import com.gy.live.global.config.AppProperties;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.Arrays;
import java.util.Optional;
import javax.crypto.SecretKey;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

@Component
public class JwtProvider {

	private static final String NICKNAME = "nickname";
	/** application.yaml에 적힌 로컬 개발용 기본값. 저장소에 공개돼 있으므로 운영에서는 쓰면 안 된다. */
	static final String DEV_DEFAULT_SECRET = "local-dev-secret-change-me-local-dev-secret-change-me";
	private static final int MIN_SECRET_BYTES = 32;

	private final SecretKey key;
	private final Duration ttl;

	public JwtProvider(AppProperties properties, Environment environment) {
		String secret = properties.jwt().secret();
		checkSecret(secret, isProduction(properties, environment));
		this.key = Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8));
		this.ttl = properties.jwt().accessTokenTtl();
	}

	public String issue(LoginUser user) {
		Instant now = Instant.now();
		return Jwts.builder()
				.subject(String.valueOf(user.id()))
				.claim(NICKNAME, user.nickname())
				.issuedAt(Date.from(now))
				.expiration(Date.from(now.plus(ttl)))
				.signWith(key)
				.compact();
	}

	/** 서명 · 만료가 올바르면 주체를, 아니면 빈 값을 돌려준다. */
	public Optional<LoginUser> parse(String token) {
		try {
			Claims claims = Jwts.parser().verifyWith(key).build().parseSignedClaims(token).getPayload();
			return Optional.of(new LoginUser(Long.valueOf(claims.getSubject()), claims.get(NICKNAME, String.class)));
		} catch (JwtException | IllegalArgumentException e) {
			return Optional.empty();
		}
	}

	public Duration ttl() {
		return ttl;
	}

	/** 운영 판단: HTTPS 쿠키(COOKIE_SECURE=true)를 쓰거나 prod 프로필이 켜져 있으면 운영으로 본다. */
	private static boolean isProduction(AppProperties properties, Environment environment) {
		boolean secureCookie = properties.cookie() != null && properties.cookie().secure();
		return secureCookie || Arrays.asList(environment.getActiveProfiles()).contains("prod");
	}

	/**
	 * 비었거나 32바이트보다 짧으면 어디서든, 운영인데 공개된 개발용 기본값이면 기동을 막는다.
	 * 기본값으로 뜨면 누구나 임의 사용자 id로 토큰을 만들 수 있다.
	 */
	static void checkSecret(String secret, boolean production) {
		if (secret == null || secret.isBlank() || secret.getBytes(StandardCharsets.UTF_8).length < MIN_SECRET_BYTES) {
			throw new IllegalStateException("JWT_SECRET은 32바이트 이상이어야 합니다.");
		}
		if (production && secret.equals(DEV_DEFAULT_SECRET)) {
			throw new IllegalStateException(
					"운영(COOKIE_SECURE=true 또는 prod 프로필)에서는 JWT_SECRET을 개발용 기본값이 아닌 무작위 값으로 설정해야 합니다.");
		}
	}
}
