package com.gy.live.support;

import org.springframework.boot.test.util.TestPropertyValues;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.containers.GenericContainer;

/** 테스트 전체가 Redis 컨테이너 하나를 함께 쓴다. */
public class RedisInitializer implements ApplicationContextInitializer<ConfigurableApplicationContext> {

	private static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

	public static String url() {
		REDIS.start();
		return "redis://" + REDIS.getHost() + ":" + REDIS.getMappedPort(6379);
	}

	@Override
	public void initialize(ConfigurableApplicationContext context) {
		TestPropertyValues.of("app.redis.url=" + url()).applyTo(context);
	}
}
