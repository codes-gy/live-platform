package com.gy.live.comment;

import com.gy.live.broadcast.Broadcast;
import com.gy.live.broadcast.BroadcastEndedEvent;
import com.gy.live.broadcast.BroadcastRepository;
import com.gy.live.broadcast.BroadcastStatus;
import com.gy.live.global.error.BusinessException;
import com.gy.live.global.error.ErrorCode;
import java.io.IOException;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter.DataWithMediaType;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import tools.jackson.databind.ObjectMapper;

/**
 * 방송별 댓글 실시간 구독(SSE). 구독 목록은 연결을 가진 서버의 메모리에 두고, 이벤트는 {@link BroadcastRelay}로 다른 서버와 주고받는다.
 *
 * <p>보내는 이벤트: {@code comment}(새 댓글) · {@code comment-updated} · {@code comment-deleted}{"id"} ·
 * {@code ended}{"broadcastId"}(그 뒤 연결을 닫는다). 모두 DB 커밋 뒤에 보낸다.
 * 연결이 끊겨 브라우저가 다시 붙으면 그 사이 댓글은 목록 API로 다시 받는다(이벤트 재전송은 하지 않는다).
 * 서버 사이 전달이 끊겨 이벤트를 놓쳤을 수 있을 때도 연결을 닫아 같은 길로 메운다.
 */
@Component
public class CommentStreams {

	static final Duration TIMEOUT = Duration.ofMinutes(30);
	/** Nginx · 로드밸런서가 조용한 연결을 끊지 않도록(보통 60초) 그보다 자주 주석 한 줄을 보낸다. */
	static final Duration HEARTBEAT = Duration.ofSeconds(20);
	private static final long RECONNECT_MILLIS = 3_000;

	private final Map<Long, Set<SseEmitter>> subscribers = new ConcurrentHashMap<>();
	private final Map<SseEmitter, StreamSlots.Slot> slots = new ConcurrentHashMap<>();
	private final BroadcastRepository broadcastRepository;
	private final BroadcastRelay relay;
	private final StreamSlots streamSlots;
	private final ObjectMapper objectMapper;
	private final ScheduledFuture<?> heartbeat;

	CommentStreams(BroadcastRepository broadcastRepository, BroadcastRelay relay, StreamSlots streamSlots,
			ObjectMapper objectMapper,
			@Qualifier("liveTaskScheduler") TaskScheduler scheduler) {
		this.broadcastRepository = broadcastRepository;
		this.relay = relay;
		this.streamSlots = streamSlots;
		this.objectMapper = objectMapper;
		this.heartbeat = scheduler.scheduleAtFixedRate(this::sendHeartbeat, HEARTBEAT);
		relay.start(this::dispatch, this::closeAllToReload);
	}

	/** clientIp가 이미 한도만큼 연결을 열고 있으면 429. */
	public SseEmitter subscribe(Long broadcastId, String clientIp) {
		StreamSlots.Slot slot = streamSlots.acquire(clientIp);
		SseEmitter emitter = new SseEmitter(TIMEOUT.toMillis());
		slots.put(emitter, slot);
		emitter.onCompletion(() -> remove(broadcastId, emitter));
		emitter.onError(e -> remove(broadcastId, emitter));
		emitter.onTimeout(emitter::complete);
		// 등록한 다음에 상태를 읽는다: 그 사이 종료가 커밋되면 상태로든 ended 이벤트로든 반드시 알게 된다
		subscribers.compute(broadcastId, (id, set) -> {
			Set<SseEmitter> emitters = set == null ? ConcurrentHashMap.newKeySet() : set;
			emitters.add(emitter);
			return emitters;
		});
		BroadcastStatus status;
		try {
			status = broadcastRepository.findById(broadcastId).map(Broadcast::getStatus).orElse(null);
		} catch (RuntimeException e) {
			remove(broadcastId, emitter);
			throw e;
		}
		if (status == null) {
			remove(broadcastId, emitter);
			throw new BusinessException(ErrorCode.BROADCAST_NOT_FOUND);
		}
		send(broadcastId, emitter, SseEmitter.event().reconnectTime(RECONNECT_MILLIS).comment("connected").build());
		if (status == BroadcastStatus.ENDED) {
			sendEndedAndClose(broadcastId, emitter);
		}
		return emitter;
	}

	@TransactionalEventListener
	void onComment(CommentEvent event) {
		sendEverywhere(switch (event) {
			case CommentEvent.Created created -> event("comment", event.broadcastId(), created.comment());
			case CommentEvent.Updated updated -> event("comment-updated", event.broadcastId(), updated.comment());
			case CommentEvent.Deleted deleted ->
					event("comment-deleted", event.broadcastId(), Map.of("id", deleted.commentId()));
		});
	}

	@TransactionalEventListener
	void onBroadcastEnded(BroadcastEndedEvent event) {
		sendEverywhere(ended(event.broadcastId()));
	}

	/** 이 서버의 시청자에게는 바로 보내고(Redis가 없어도 된다), 다른 서버에는 한 번 발행한다. */
	private void sendEverywhere(StreamEvent event) {
		dispatch(event);
		relay.publish(event);
	}

	/** 이 서버의 시청자에게 보낸다. 다른 서버에서 온 이벤트도 여기로 온다. */
	private void dispatch(StreamEvent event) {
		Set<DataWithMediaType> items = toSse(event);
		emittersOf(event.broadcastId()).forEach(emitter -> {
			send(event.broadcastId(), emitter, items);
			if (event.name().equals(StreamEvent.ENDED)) {
				remove(event.broadcastId(), emitter);
				emitter.complete();
			}
		});
	}

	/** 놓친 이벤트가 있을 수 있다. 연결을 닫으면 브라우저가 다시 붙으며 목록을 새로 받고, 끝난 방송이면 ended를 받는다. */
	private void closeAllToReload() {
		subscribers.forEach((broadcastId, emitters) -> emitters.forEach(emitter -> {
			remove(broadcastId, emitter);
			emitter.complete();
		}));
	}

	void sendHeartbeat() {
		Set<DataWithMediaType> ping = SseEmitter.event().comment("ping").build();
		subscribers.forEach((broadcastId, emitters) -> emitters.forEach(emitter -> send(broadcastId, emitter, ping)));
		streamSlots.renew();
		relay.announceMissed();
	}

	int subscriberCount(Long broadcastId) {
		return emittersOf(broadcastId).size();
	}

	/**
	 * 서버가 내려가기 시작할 때 바로 닫는다. 빈이 사라질 때(PreDestroy)까지 두면 웹 서버가 열린 스트림을 기다리느라
	 * 종료가 30초 늦어지고, 시청자도 그만큼 늦게 다른 서버로 옮겨 간다.
	 */
	@EventListener(ContextClosedEvent.class)
	void closeAll() {
		heartbeat.cancel(false);
		relay.stop();
		closeAllToReload();
	}

	private void sendEndedAndClose(Long broadcastId, SseEmitter emitter) {
		remove(broadcastId, emitter);
		send(broadcastId, emitter, toSse(ended(broadcastId)));
		emitter.complete();
	}

	private StreamEvent ended(Long broadcastId) {
		return event(StreamEvent.ENDED, broadcastId, Map.of("broadcastId", broadcastId));
	}

	private StreamEvent event(String name, Long broadcastId, Object data) {
		return new StreamEvent(name, broadcastId, objectMapper.writeValueAsString(data));
	}

	private static Set<DataWithMediaType> toSse(StreamEvent event) {
		return SseEmitter.event().name(event.name()).data(event.data()).build();
	}

	private Set<SseEmitter> emittersOf(Long broadcastId) {
		return subscribers.getOrDefault(broadcastId, Set.of());
	}

	private void send(Long broadcastId, SseEmitter emitter, Set<DataWithMediaType> items) {
		try {
			emitter.send(items);
		} catch (IOException | IllegalStateException e) {
			// 끊긴 연결(IOException)이나 이미 닫힌 연결. 컨테이너가 onError · onCompletion도 부른다
			remove(broadcastId, emitter);
		}
	}

	private void remove(Long broadcastId, SseEmitter emitter) {
		subscribers.computeIfPresent(broadcastId, (id, emitters) -> {
			emitters.remove(emitter);
			return emitters.isEmpty() ? null : emitters;
		});
		// 끝난 연결 하나에 여러 번 불린다. 자리는 한 번만 돌려준다
		StreamSlots.Slot slot = slots.remove(emitter);
		if (slot != null) {
			streamSlots.release(slot);
		}
	}
}
