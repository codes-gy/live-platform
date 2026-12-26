package com.gy.live.comment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.gy.live.global.redis.SharedRedis;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.TaskScheduler;
import tools.jackson.databind.json.JsonMapper;

/** 발행이 실패했을 때의 뒤처리. 실제 전달은 MultiServerTest가 확인한다. */
class BroadcastRelayTest {

	private final List<String> published = new ArrayList<>();
	private final List<StreamEvent> received = new ArrayList<>();
	private boolean redisDown;
	private int missed;
	private BroadcastRelay sender;
	private BroadcastRelay receiver;

	@BeforeEach
	void setUp() {
		sender = relay();
		receiver = relay();
		receiver.start(received::add, () -> missed++);
	}

	@SuppressWarnings("unchecked")
	private BroadcastRelay relay() {
		StringRedisTemplate template = mock(StringRedisTemplate.class);
		when(template.convertAndSend(any(), any())).thenAnswer(call -> {
			published.add(call.getArgument(1));
			return 1L;
		});
		SharedRedis redis = mock(SharedRedis.class);
		when(redis.call(any(), any())).thenAnswer(call -> redisDown
				? call.<Supplier<Object>>getArgument(1).get()
				: call.<Function<StringRedisTemplate, Object>>getArgument(0).apply(template));
		ObjectProvider<RedisConnectionFactory> factory = mock(ObjectProvider.class);
		when(factory.getIfAvailable()).thenReturn(mock(RedisConnectionFactory.class));
		return new BroadcastRelay(redis, factory, JsonMapper.builder().build(), mock(TaskScheduler.class));
	}

	private static void deliver(String body, BroadcastRelay to) {
		Message message = mock(Message.class);
		when(message.getBody()).thenReturn(body.getBytes(StandardCharsets.UTF_8));
		to.onMessage(message, null);
	}

	@Test
	void 발행에_실패했으면_Redis가_돌아온_뒤_놓쳤다고_한_번_알린다() {
		redisDown = true;
		sender.publish(new StreamEvent("comment", 1L, "{}"));
		sender.announceMissed();
		assertThat(published).isEmpty();

		redisDown = false;
		sender.announceMissed();
		sender.announceMissed();

		assertThat(published).hasSize(1);
		deliver(published.getFirst(), receiver);
		assertThat(missed).isEqualTo(1);
		assertThat(received).isEmpty();
	}

	@Test
	void 발행에_성공했으면_따로_알리지_않는다() {
		StreamEvent event = new StreamEvent("comment", 1L, "{\"content\":\"안녕\"}");
		sender.publish(event);
		sender.announceMissed();

		assertThat(published).hasSize(1);
		deliver(published.getFirst(), receiver);
		assertThat(received).containsExactly(event);
	}

	@Test
	void 자기가_보낸_메시지는_버린다() {
		receiver.publish(new StreamEvent("comment", 1L, "{}"));

		deliver(published.getFirst(), receiver);

		assertThat(received).isEmpty();
	}
}
