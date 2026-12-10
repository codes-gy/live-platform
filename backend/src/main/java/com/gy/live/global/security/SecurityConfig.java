package com.gy.live.global.security;

import com.gy.live.global.config.AppProperties;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.authorization.AuthorizationManager;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.RequestAuthorizationContext;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

@Configuration
public class SecurityConfig {

	/** 로그인 없이 쓰는 경로. 방송 목록 · 상세 · 시청은 공모전 요구사항상 비로그인도 허용한다. */
	private static final String[] PUBLIC_POST = {
			"/api/auth/signup", "/api/auth/login", "/api/auth/logout",
			// 시청 토큰은 비로그인도 받는다. 웹훅은 LiveKit 서명으로 따로 검증한다
			"/api/broadcasts/*/viewer-token", "/api/livekit/webhook"
	};
	/** 방송 아래 GET 전부(목록 · 상세 · 썸네일 · 댓글 목록 · 댓글 실시간 구독)와 프로필 이미지. 댓글 작성 · 수정 · 삭제는 인증 필요. */
	private static final String[] PUBLIC_GET = {
			"/api/broadcasts", "/api/broadcasts/**", "/api/users/*/avatar", "/api/recordings", "/api/recordings/**",
			"/actuator/health", "/swagger-ui/**", "/v3/api-docs/**"
	};

	@Bean
	SecurityFilterChain securityFilterChain(HttpSecurity http, JwtProvider jwtProvider,
			SecurityErrorHandlers errorHandlers, @Value("${app.metrics.token:}") String metricsToken) throws Exception {
		return http
				// 세션 대신 HttpOnly + SameSite=Lax 쿠키의 JWT를 쓴다. 다른 사이트 요청에는 쿠키가 붙지 않아 CSRF 토큰을 따로 두지 않는다.
				.csrf(AbstractHttpConfigurer::disable)
				.cors(cors -> {})
				.httpBasic(AbstractHttpConfigurer::disable)
				.formLogin(AbstractHttpConfigurer::disable)
				.logout(AbstractHttpConfigurer::disable)
				.sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
				.authorizeHttpRequests(auth -> auth
						.requestMatchers(HttpMethod.POST, PUBLIC_POST).permitAll()
						.requestMatchers(HttpMethod.GET, PUBLIC_GET).permitAll()
						// 운영 지표는 로그인과 별개인 수집용 토큰으로만 연다(로그인 사용자도 못 본다)
						.requestMatchers(HttpMethod.GET, "/actuator/prometheus").access(metricsToken(metricsToken))
						.anyRequest().authenticated())
				.exceptionHandling(e -> e
						.authenticationEntryPoint(errorHandlers.entryPoint())
						.accessDeniedHandler(errorHandlers.accessDeniedHandler()))
				.addFilterBefore(new JwtAuthenticationFilter(jwtProvider), UsernamePasswordAuthenticationFilter.class)
				.build();
	}

	/** Authorization: Bearer <METRICS_TOKEN>이 정확히 같을 때만 허용. 토큰을 설정하지 않았으면 항상 거절. */
	static AuthorizationManager<RequestAuthorizationContext> metricsToken(String token) {
		byte[] expected = ("Bearer " + token).getBytes(StandardCharsets.UTF_8);
		return (authentication, context) -> {
			String header = context.getRequest().getHeader(HttpHeaders.AUTHORIZATION);
			boolean ok = token != null && !token.isBlank() && header != null
					&& MessageDigest.isEqual(expected, header.getBytes(StandardCharsets.UTF_8));
			return new AuthorizationDecision(ok);
		};
	}

	@Bean
	CorsConfigurationSource corsConfigurationSource(AppProperties properties) {
		CorsConfiguration config = new CorsConfiguration();
		config.setAllowedOrigins(properties.corsAllowedOrigins());
		config.setAllowedMethods(List.of("GET", "POST", "PATCH", "PUT", "DELETE", "OPTIONS"));
		config.setAllowedHeaders(List.of("*"));
		config.setAllowCredentials(true);
		UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
		source.registerCorsConfiguration("/api/**", config);
		return source;
	}
}
