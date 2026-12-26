package com.gy.live.global.redis;

import io.lettuce.core.ClientOptions;
import io.lettuce.core.RedisURI;
import io.lettuce.core.SocketOptions;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.util.StringUtils;

/** app.redis.url이 있을 때만 Redis를 쓴다. 비어 있으면 서버 한 대로 보고 {@link SharedRedis}가 메모리로 동작시킨다. */
@Configuration
@Conditional(RedisConfig.UrlPresent.class)
class RedisConfig {

	/** 로그인, 댓글 요청이 Redis를 기다리는 최대 시간. 넘으면 메모리로 처리한다. */
	private static final Duration TIMEOUT = Duration.ofMillis(500);

	@Bean
	LettuceConnectionFactory redisConnectionFactory(@Value("${app.redis.url}") String url) {
		RedisURI uri = RedisURI.create(url);
		LettuceClientConfiguration client = LettuceClientConfiguration.builder()
				.clientOptions(ClientOptions.builder()
						// 끊긴 동안 명령을 쌓아 두지 않고 바로 실패시킨다
						.disconnectedBehavior(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS)
						// 구독 연결은 오가는 것이 없으면 조용히 끊긴 것을 모른다. TCP keepalive로 1분 안에 알아챈다
						.socketOptions(SocketOptions.builder().connectTimeout(TIMEOUT)
								.keepAlive(SocketOptions.KeepAliveOptions.builder().enable()
										.idle(Duration.ofSeconds(30)).interval(Duration.ofSeconds(10)).count(3).build())
								.build())
						.build())
				// rediss:// 와 ?verifyPeer=NONE 도 주소에서 읽는다
				.apply(uri)
				.commandTimeout(TIMEOUT)
				.build();
		return new LettuceConnectionFactory(LettuceConnectionFactory.createRedisConfiguration(uri), client);
	}

	@Bean
	StringRedisTemplate redisTemplate(LettuceConnectionFactory connectionFactory) {
		return new StringRedisTemplate(connectionFactory);
	}

	static class UrlPresent implements Condition {

		@Override
		public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
			return StringUtils.hasText(context.getEnvironment().getProperty("app.redis.url"));
		}
	}
}
