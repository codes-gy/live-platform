package com.gy.live.comment;

import com.gy.live.global.config.LimitProperties;
import com.gy.live.global.error.ErrorCode;
import com.gy.live.global.ratelimit.RateLimitedException;
import com.gy.live.global.redis.SharedRedis;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

/**
 * 접속 IP당 동시 댓글 스트림 수 제한. 연결 하나가 서버 자원을 30분까지 붙잡기 때문이다.
 *
 * <p>연결마다 만료 시각이 있는 자리를 Redis 정렬 집합에 두고 하트비트 때 늘린다.
 * 횟수만 올리고 내리면(INCR, DECR) 서버가 죽었을 때 그 서버의 연결 수가 영영 남는다.
 */
@Component
class StreamSlots {

	/** 서버가 죽으면 이 시간 뒤 자리가 풀린다. 하트비트(20초)를 두 번 놓쳐도 유지된다. */
	private static final Duration LEASE = Duration.ofSeconds(60);
	private static final Duration RETRY_AFTER = Duration.ofSeconds(30);

	private static final RedisScript<Long> ACQUIRE = RedisScript.of("""
			local time = redis.call('TIME')
			local now = time[1] * 1000 + math.floor(time[2] / 1000)
			redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', now)
			if redis.call('ZCARD', KEYS[1]) >= tonumber(ARGV[2]) then return 0 end
			redis.call('ZADD', KEYS[1], now + ARGV[1], ARGV[3])
			redis.call('PEXPIRE', KEYS[1], ARGV[1])
			return 1
			""", Long.class);

	private static final RedisScript<Long> RENEW = RedisScript.of("""
			local time = redis.call('TIME')
			local expires = time[1] * 1000 + math.floor(time[2] / 1000) + ARGV[1]
			for i = 2, #ARGV do redis.call('ZADD', KEYS[1], expires, ARGV[i]) end
			redis.call('PEXPIRE', KEYS[1], ARGV[1])
			return 1
			""", Long.class);

	private final SharedRedis redis;
	private final int maxPerIp;
	/** 이 서버가 잡은 자리. 하트비트 때 늘릴 목록이고, Redis를 못 쓰면 이것으로 센다. */
	private final Map<String, Set<String>> mine = new ConcurrentHashMap<>();

	StreamSlots(SharedRedis redis, LimitProperties limits) {
		this.redis = redis;
		this.maxPerIp = limits.streamsPerIp();
	}

	record Slot(String ip, String id) {
	}

	Slot acquire(String ip) {
		Slot slot = new Slot(ip, UUID.randomUUID().toString());
		boolean acquired = redis.call(
				r -> r.execute(ACQUIRE, List.of(key(ip)), lease(), String.valueOf(maxPerIp), slot.id()) == 1L
						&& hold(slot, Integer.MAX_VALUE),
				() -> hold(slot, maxPerIp));
		if (!acquired) {
			throw new RateLimitedException(ErrorCode.TOO_MANY_STREAMS, RETRY_AFTER);
		}
		return slot;
	}

	void release(Slot slot) {
		mine.computeIfPresent(slot.ip(), (ip, ids) -> {
			ids.remove(slot.id());
			return ids.isEmpty() ? null : ids;
		});
		redis.call(r -> r.opsForZSet().remove(key(slot.ip()), slot.id()), () -> 0L);
	}

	void renew() {
		for (Map.Entry<String, Set<String>> entry : mine.entrySet()) {
			List<String> args = new ArrayList<>(List.of(lease()));
			args.addAll(entry.getValue());
			boolean renewed = redis.call(
					r -> r.execute(RENEW, List.of(key(entry.getKey())), args.toArray()) == 1L, () -> false);
			if (!renewed) {
				// Redis가 응답하지 않는데 IP마다 기다리면 하트비트가 밀린다
				return;
			}
		}
	}

	private boolean hold(Slot slot, int max) {
		boolean[] held = {false};
		mine.compute(slot.ip(), (ip, ids) -> {
			Set<String> set = ids == null ? ConcurrentHashMap.newKeySet() : ids;
			held[0] = set.size() < max && set.add(slot.id());
			return set.isEmpty() ? null : set;
		});
		return held[0];
	}

	private static String key(String ip) {
		return "comment-streams:" + ip;
	}

	private static String lease() {
		return String.valueOf(LEASE.toMillis());
	}
}
