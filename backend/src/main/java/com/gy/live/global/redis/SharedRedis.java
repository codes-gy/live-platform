package com.gy.live.global.redis;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/** 여러 서버가 함께 쓰는 값은 Redis에 두고, Redis가 설정되지 않았거나 응답하지 않으면 이 서버 메모리로 처리한다. */
@Component
public class SharedRedis {

	private static final Logger log = LoggerFactory.getLogger(SharedRedis.class);

	private final StringRedisTemplate redis;
	private final AtomicBoolean down = new AtomicBoolean();

	SharedRedis(ObjectProvider<StringRedisTemplate> redis) {
		this.redis = redis.getIfAvailable();
	}

	public <T> T call(Function<StringRedisTemplate, T> shared, Supplier<T> local) {
		if (redis == null) {
			return local.get();
		}
		T result;
		try {
			result = shared.apply(redis);
		} catch (DataAccessException | IllegalStateException e) {
			// IllegalStateException: 서버가 내려가며 연결 팩토리가 먼저 멈춘 경우
			// 요청마다 쌓이지 않게 상태가 바뀔 때만 남긴다
			if (down.compareAndSet(false, true)) {
				log.warn("Redis를 쓸 수 없어 이 서버 메모리로 처리합니다(요청 제한은 서버별, 댓글은 이 서버의 시청자에게만)", e);
			}
			return local.get();
		}
		if (down.compareAndSet(true, false)) {
			log.info("Redis를 다시 씁니다");
		}
		return result;
	}
}
