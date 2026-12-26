package com.gy.live.global.ratelimit;

import com.gy.live.global.config.LimitProperties.Rule;
import com.gy.live.global.error.ErrorCode;
import com.gy.live.global.redis.SharedRedis;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

/**
 * 고정 창 횟수 제한. 서버가 여러 대여도 Redis에서 합쳐 센다.
 * Redis를 쓸 수 없으면 요청을 막지 않고 이 서버 메모리로 계속 센다(한도가 서버 수만큼 느슨해진다).
 */
@Component
public class RateLimiter {

	/** 메모리 기록이 이만큼 쌓이면 끝난 창을 치운다. */
	private static final int SWEEP_THRESHOLD = 10_000;

	/** 하나라도 한도에 닿았으면 아무것도 세지 않고 남은 시간(ms)을, 아니면 모두 하나씩 올리고 0을 준다. */
	private static final RedisScript<Long> ACQUIRE = RedisScript.of("""
			local wait = 0
			for i, key in ipairs(KEYS) do
			  if tonumber(redis.call('GET', key) or '0') >= tonumber(ARGV[i * 2 - 1]) then
			    wait = math.max(wait, redis.call('PTTL', key), 1)
			  end
			end
			if wait > 0 then return wait end
			for i, key in ipairs(KEYS) do
			  if redis.call('INCR', key) == 1 then redis.call('PEXPIRE', key, ARGV[i * 2]) end
			end
			return 0
			""", Long.class);

	private static final RedisScript<Long> RELEASE = RedisScript.of("""
			if tonumber(redis.call('GET', KEYS[1]) or '0') > 0 then return redis.call('DECR', KEYS[1]) end
			return 0
			""", Long.class);

	private final SharedRedis redis;
	private final Map<String, Window> local = new HashMap<>();

	public RateLimiter(SharedRedis redis) {
		this.redis = redis;
	}

	/** 무엇을(name) 누구 기준으로(subject) 세는지와 한도. */
	public record Limit(String key, Rule rule) {

		public static Limit of(String name, String subject, Rule rule) {
			return new Limit("limit:" + name + ":" + sha256(subject), rule);
		}
	}

	/** 모든 한도에서 한 자리씩 잡는다. 확인과 증가가 한 번에 일어나 동시에 몰려도 한도를 넘지 않는다. */
	public void acquire(ErrorCode code, Limit... limits) {
		List<String> keys = new ArrayList<>();
		List<String> args = new ArrayList<>();
		for (Limit limit : limits) {
			keys.add(limit.key());
			args.add(String.valueOf(limit.rule().max()));
			args.add(String.valueOf(limit.rule().window().toMillis()));
		}
		long wait = redis.call(r -> r.execute(ACQUIRE, keys, args.toArray()), () -> acquireLocal(limits));
		if (wait > 0) {
			throw new RateLimitedException(code, Duration.ofMillis(wait));
		}
	}

	/** 잡은 자리 하나를 돌려준다. */
	public void release(Limit limit) {
		redis.call(r -> r.execute(RELEASE, List.of(limit.key())), () -> releaseLocal(limit));
	}

	/** 기록을 지운다. */
	public void reset(Limit limit) {
		redis.call(r -> r.delete(limit.key()), () -> resetLocal(limit));
	}

	private synchronized long acquireLocal(Limit... limits) {
		long now = System.nanoTime();
		if (local.size() > SWEEP_THRESHOLD) {
			local.values().removeIf(window -> window.remaining(now) <= 0);
		}
		long wait = 0;
		for (Limit limit : limits) {
			Window window = local.get(limit.key());
			if (window != null && window.remaining(now) <= 0) {
				local.remove(limit.key());
			} else if (window != null && window.count >= limit.rule().max()) {
				wait = Math.max(wait, Math.ceilDiv(window.remaining(now), 1_000_000L));
			}
		}
		if (wait == 0) {
			for (Limit limit : limits) {
				local.computeIfAbsent(limit.key(), k -> new Window(now + limit.rule().window().toNanos())).count++;
			}
		}
		return wait;
	}

	private synchronized Long releaseLocal(Limit limit) {
		Window window = local.get(limit.key());
		if (window != null && window.count > 0) {
			window.count--;
		}
		return 0L;
	}

	private synchronized Boolean resetLocal(Limit limit) {
		return local.remove(limit.key()) != null;
	}

	/** 이메일, IP를 그대로 Redis에 두지 않고, 요청이 보낸 값이 길어도 키 길이를 일정하게 한다. */
	private static String sha256(String value) {
		try {
			return HexFormat.of().formatHex(
					MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}

	private static final class Window {

		private final long endsAt;
		private int count;

		private Window(long endsAt) {
			this.endsAt = endsAt;
		}

		private long remaining(long now) {
			return endsAt - now;
		}
	}
}
