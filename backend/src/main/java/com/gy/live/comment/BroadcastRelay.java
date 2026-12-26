package com.gy.live.comment;

import com.gy.live.global.redis.SharedRedis;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.task.SimpleAsyncTaskExecutor;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.SubscriptionListener;
import org.springframework.data.redis.listener.PatternTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/**
 * 댓글, 종료 이벤트를 Redis Pub/Sub(채널 {@code broadcast:{id}})으로 다른 서버에 전달한다. 설계 이유는 ADR 0014.
 *
 * <p>자기 서버의 시청자에게는 {@link CommentStreams}가 직접 보내므로, 자기가 발행한 메시지는 되돌아와도 버린다.
 * Pub/Sub은 지난 메시지를 다시 주지 않는다. 놓쳤을 수 있으면 onMissed로 알려 브라우저가 목록을 다시 받게 한다.
 */
@Component
class BroadcastRelay implements MessageListener, SubscriptionListener {

	private static final Logger log = LoggerFactory.getLogger(BroadcastRelay.class);
	private static final String CHANNEL_PREFIX = "broadcast:";
	private static final String MISSED = "missed";
	private static final Duration RETRY = Duration.ofSeconds(5);

	private final String serverId = UUID.randomUUID().toString();
	private final SharedRedis redis;
	private final ObjectMapper objectMapper;
	private final TaskScheduler scheduler;
	/** 구독 스레드 하나로 순서대로 처리한다(댓글 뒤 삭제가 뒤집히지 않게). */
	private final ExecutorService dispatcher = Executors.newSingleThreadExecutor(
			Thread.ofPlatform().name("broadcast-relay").daemon().factory());
	private final RedisMessageListenerContainer container;
	private volatile boolean publishFailed;
	private volatile boolean stopped;
	private Consumer<StreamEvent> onEvent;
	private Runnable onMissed;

	BroadcastRelay(SharedRedis redis, ObjectProvider<RedisConnectionFactory> connectionFactory,
			ObjectMapper objectMapper, @Qualifier("liveTaskScheduler") TaskScheduler scheduler) {
		this.redis = redis;
		this.objectMapper = objectMapper;
		this.scheduler = scheduler;
		RedisConnectionFactory factory = connectionFactory.getIfAvailable();
		this.container = factory == null ? null : new RedisMessageListenerContainer();
		if (container != null) {
			container.setConnectionFactory(factory);
			container.setTaskExecutor(dispatcher);
			container.setSubscriptionExecutor(new SimpleAsyncTaskExecutor("broadcast-subscribe-"));
			container.setRecoveryInterval(RETRY.toMillis());
			container.afterPropertiesSet();
			container.addMessageListener(this, new PatternTopic(CHANNEL_PREFIX + "*"));
		}
	}

	/** 다른 서버에서 온 이벤트는 onEvent로, 놓친 이벤트가 있을 수 있으면 onMissed로 알린다. */
	void start(Consumer<StreamEvent> onEvent, Runnable onMissed) {
		this.onEvent = onEvent;
		this.onMissed = onMissed;
		if (container != null) {
			// Redis가 없어도 서버는 떠야 하므로 구독은 뒤에서 될 때까지 시도한다
			scheduler.scheduleWithFixedDelay(this::ensureSubscribed, RETRY);
		}
	}

	private void ensureSubscribed() {
		if (stopped || container.isRunning()) {
			return;
		}
		try {
			container.start();
		} catch (RuntimeException e) {
			log.warn("댓글 전달용 Redis 구독 실패, {}초 뒤 다시 시도합니다: {}", RETRY.toSeconds(), e.getMessage());
			container.stop();
		}
	}

	void publish(StreamEvent event) {
		if (!send(CHANNEL_PREFIX + event.broadcastId(), event)) {
			publishFailed = true;
		}
	}

	/** 발행에 실패한 적이 있으면, Redis가 돌아온 뒤 다른 서버에 놓친 이벤트가 있다고 알린다. 하트비트 때 부른다. */
	void announceMissed() {
		if (publishFailed && send(CHANNEL_PREFIX + MISSED, new StreamEvent(MISSED, null, null))) {
			publishFailed = false;
		}
	}

	private boolean send(String channel, StreamEvent event) {
		if (container == null) {
			return true;
		}
		String body = objectMapper.writeValueAsString(new Envelope(serverId, event));
		return redis.call(r -> {
			r.convertAndSend(channel, body);
			return true;
		}, () -> false);
	}

	@Override
	public void onMessage(Message message, byte[] pattern) {
		Envelope envelope = objectMapper.readValue(
				new String(message.getBody(), StandardCharsets.UTF_8), Envelope.class);
		if (envelope.serverId().equals(serverId)) {
			return;
		}
		if (MISSED.equals(envelope.event().name())) {
			onMissed.run();
		} else {
			onEvent.accept(envelope.event());
		}
	}

	/** 처음 구독하거나 끊겼다 다시 구독했을 때. 그 사이 다른 서버의 이벤트를 놓쳤을 수 있다. */
	@Override
	public void onPatternSubscribed(byte[] pattern, long count) {
		dispatcher.execute(onMissed);
	}

	/** 다른 서버의 이벤트를 그만 받는다. 남은 요청이 쓰는 댓글은 계속 발행한다. */
	void stop() {
		stopped = true;
		if (container != null) {
			container.stop();
		}
		dispatcher.shutdown();
	}

	record Envelope(String serverId, StreamEvent event) {
	}
}
