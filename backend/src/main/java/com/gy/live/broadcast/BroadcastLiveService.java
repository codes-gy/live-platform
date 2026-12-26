package com.gy.live.broadcast;

import com.gy.live.broadcast.dto.BroadcastResponse;
import com.gy.live.broadcast.dto.LiveAccessResponse;
import com.gy.live.global.config.AppProperties;
import com.gy.live.global.error.BusinessException;
import com.gy.live.global.error.ErrorCode;
import com.gy.live.global.metrics.LiveMetrics;
import com.gy.live.global.security.LoginUser;
import com.gy.live.livekit.LiveKitException;
import com.gy.live.livekit.LiveKitRoomClient;
import com.gy.live.livekit.LiveKitTokenIssuer;
import com.gy.live.livekit.RoomNames;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 송출 제어: 시작 · 종료 · 접속 토큰 · LiveKit 이벤트로 인한 종료.
 *
 * <p>DB 상태 변경은 행 잠금 안에서 짧게 끝내고, LiveKit 호출(네트워크)은 트랜잭션 밖에서 한다.
 * 시작은 방을 먼저 만들고 나서 LIVE로 바꾼다(방 만들기에 실패하면 상태가 그대로). 종료는 ENDED로 바꾼 뒤
 * 방을 닫는다(방 닫기에 실패해도 방송은 종료로 남고, 남은 방은 LiveKit이 빈 방 시간 뒤 닫는다).
 */
@Service
public class BroadcastLiveService {

	private static final Logger log = LoggerFactory.getLogger(BroadcastLiveService.class);
	private static final String GUEST_NAME = "시청자";

	private final BroadcastService broadcastService;
	private final BroadcastRepository broadcastRepository;
	private final LiveKitRoomClient roomClient;
	private final LiveKitTokenIssuer tokenIssuer;
	private final TransactionTemplate tx;
	private final TaskScheduler scheduler;
	private final Duration broadcasterGrace;
	private final ApplicationEventPublisher events;
	private final LiveMetrics metrics;
	private final Set<Long> recheckPending = ConcurrentHashMap.newKeySet();

	public BroadcastLiveService(BroadcastService broadcastService, BroadcastRepository broadcastRepository,
			LiveKitRoomClient roomClient, LiveKitTokenIssuer tokenIssuer, TransactionTemplate tx,
			@Qualifier("liveTaskScheduler") TaskScheduler scheduler, AppProperties properties,
			ApplicationEventPublisher events, LiveMetrics metrics) {
		this.broadcastService = broadcastService;
		this.broadcastRepository = broadcastRepository;
		this.roomClient = roomClient;
		this.tokenIssuer = tokenIssuer;
		this.tx = tx;
		this.scheduler = scheduler;
		this.broadcasterGrace = properties.livekit().broadcasterGrace();
		this.events = events;
		this.metrics = metrics;
	}

	/** 소유자만. READY → LIVE로 바꾸고 송출 토큰을 준다. */
	public LiveAccessResponse start(LoginUser user, Long broadcastId) {
		// 1) 권한 · 상태를 먼저 확인해서, 남의 방송이나 종료된 방송이면 LiveKit을 부르지 않는다
		tx.executeWithoutResult(status -> requireStartable(broadcastService.findOwned(user.id(), broadcastId)));

		// 2) 방을 미리 만든다: 아무도 안 들어오면 emptyTimeout 뒤 닫히고 웹훅으로 방송이 종료된다
		String roomName = RoomNames.of(broadcastId);
		callLiveKit(() -> roomClient.createRoom(roomName));

		// 3) 잠금 안에서 다시 확인하며 LIVE로 바꾼다(동시에 두 번 눌러도 한 번만 시작)
		BroadcastResponse started = tx.execute(status -> {
			Broadcast broadcast = broadcastService.lockOwned(user.id(), broadcastId);
			broadcast.start();
			events.publishEvent(new BroadcastStartedEvent(broadcast.getId()));
			return BroadcastResponse.from(broadcast);
		});
		return publisherAccess(user, roomName, started);
	}

	/** 소유자만, 방송 중일 때. 새로고침 · 재접속할 때 송출 토큰을 다시 받는다. */
	public LiveAccessResponse publisherToken(LoginUser user, Long broadcastId) {
		BroadcastResponse broadcast = tx.execute(status -> {
			Broadcast owned = broadcastService.findOwned(user.id(), broadcastId);
			owned.checkLive();
			return BroadcastResponse.from(owned);
		});
		return publisherAccess(user, RoomNames.of(broadcastId), broadcast);
	}

	/** 누구나(로그인 없이도), 방송 중일 때. 받기만 하는 토큰. */
	public LiveAccessResponse viewerToken(LoginUser userOrNull, Long broadcastId) {
		BroadcastResponse broadcast = tx.execute(status -> {
			Broadcast found = broadcastRepository.findWithOwnerById(broadcastId)
					.orElseThrow(() -> new BusinessException(ErrorCode.BROADCAST_NOT_FOUND));
			found.checkLive();
			return BroadcastResponse.from(found);
		});
		String identity = RoomNames.newViewerIdentity();
		String name = userOrNull == null ? GUEST_NAME : userOrNull.nickname();
		String roomName = RoomNames.of(broadcastId);
		return new LiveAccessResponse(tokenIssuer.serverUrl(), roomName, identity,
				tokenIssuer.viewerToken(roomName, identity, name), broadcast);
	}

	/** 소유자만. LIVE → ENDED로 바꾸고 방을 닫아 송출을 끊는다. 이미 종료됐으면 그대로 돌려준다(두 번 눌러도 안전). */
	public BroadcastResponse end(LoginUser user, Long broadcastId) {
		BroadcastResponse ended = tx.execute(status -> {
			Broadcast broadcast = broadcastService.lockOwned(user.id(), broadcastId);
			if (broadcast.getStatus() != BroadcastStatus.ENDED) {
				endLocked(broadcast);
			}
			return BroadcastResponse.from(broadcast);
		});
		closeRoomQuietly(RoomNames.of(broadcastId));
		return ended;
	}

	/** 웹훅 room_finished: 방이 닫혔는데(방송자가 안 돌아옴, 아무도 안 들어옴) 아직 LIVE면 종료로 맞춘다. */
	public void onRoomFinished(String roomName) {
		RoomNames.broadcastIdOf(roomName).ifPresent(id -> endBySystem(id, "방 종료", b -> true));
	}

	/**
	 * 웹훅 participant_left(방송자): 시청자가 남아 있으면 방이 닫히지 않으므로 따로 챙긴다.
	 * 새로고침일 수 있어 바로 끝내지 않고, 유예 시간 뒤에도 방송자가 없으면 종료한다.
	 */
	public void onParticipantLeft(String roomName, String identity) {
		if (!RoomNames.isBroadcaster(identity)) {
			return;
		}
		RoomNames.broadcastIdOf(roomName).ifPresent(id -> {
			Instant leftAt = now();
			if (broadcastRepository.touchBroadcasterPresence(id, leftAt) > 0) {
				scheduler.schedule(() -> endIfBroadcasterGone(id, identity, leftAt), leftAt.plus(broadcasterGrace));
			}
		});
	}

	/** 웹훅 participant_joined(방송자): 돌아왔으니 앞선 이탈의 유예를 무효로 한다. 다시 나가면 그때부터 새로 센다. */
	public void onParticipantJoined(String roomName, String identity) {
		if (!RoomNames.isBroadcaster(identity)) {
			return;
		}
		RoomNames.broadcastIdOf(roomName).ifPresent(id -> broadcastRepository.touchBroadcasterPresence(id, now()));
	}

	/**
	 * 웹훅이 유실돼도(로컬은 웹훅 없음, 운영은 야간 dyno 정지) LIVE로 남은 방송을 정리한다.
	 * 방송자가 방에 없으면 새로고침일 수 있으니 바로 끝내지 않고, 유예 시간 뒤 다시 확인해서도 없을 때만 끝낸다.
	 * 상태는 DB(startedAt)와 LiveKit에서만 읽으므로 재시작해도 다음 주기에 다시 찾아낸다.
	 * LiveKit을 못 부르면 그 실행은 접고 아무것도 끝내지 않는다.
	 */
	public void reconcileLive() {
		Instant startedBefore = Instant.now().minus(broadcasterGrace);
		long viewers = 0;
		for (LiveBroadcastRef live : broadcastRepository.findLiveStartedBefore(startedBefore)) {
			List<String> participants;
			try {
				participants = roomClient.participantIdentities(RoomNames.of(live.id()));
			} catch (RuntimeException e) {
				// 지표도 갱신하지 않는다: 일부 방만 센 값(틀린 0 포함)을 남기지 않는다
				log.warn("LIVE 방송 정리 중단: LiveKit 확인 실패", e);
				return;
			}
			viewers += participants.stream().filter(RoomNames::isViewer).count();
			if (participants.contains(RoomNames.broadcasterIdentity(live.ownerId()))) {
				continue;
			}
			scheduleRecheck(live);
		}
		metrics.recordLive(broadcastRepository.countByStatus(BroadcastStatus.LIVE), viewers);
	}

	private void scheduleRecheck(LiveBroadcastRef live) {
		if (!recheckPending.add(live.id())) {
			return;
		}
		String identity = RoomNames.broadcasterIdentity(live.ownerId());
		Instant absentSince = now();
		scheduler.schedule(() -> {
			try {
				endIfBroadcasterGone(live.id(), identity, absentSince);
			} finally {
				recheckPending.remove(live.id());
			}
		}, absentSince.plus(broadcasterGrace));
	}

	/** DB(마이크로초)에 저장한 시각과 비교하므로 같은 단위로 자른다. */
	private static Instant now() {
		return Instant.now().truncatedTo(ChronoUnit.MICROS);
	}

	/** absentSince부터 센 유예가 끝났을 때 부른다. 그 뒤에 방송자가 드나들었으면 새 유예가 따로 있으므로 끝내지 않는다. */
	void endIfBroadcasterGone(Long broadcastId, String identity, Instant absentSince) {
		String roomName = RoomNames.of(broadcastId);
		try {
			if (roomClient.hasParticipant(roomName, identity)) {
				return;
			}
		} catch (RuntimeException e) {
			// 확인할 수 없으면 끝내지 않는다. 방이 비면 room_finished가 정리한다
			log.warn("방송자 재접속 확인 실패: broadcast={}", broadcastId, e);
			return;
		}
		if (endBySystem(broadcastId, "방송자 이탈", b -> !b.broadcasterMovedAfter(absentSince))) {
			closeRoomQuietly(roomName);
		}
	}

	/** @return 이번 호출로 종료했으면 true */
	private boolean endBySystem(Long broadcastId, String reason, Predicate<Broadcast> condition) {
		Boolean ended = tx.execute(status -> broadcastRepository.findForUpdateById(broadcastId)
				.filter(b -> b.getStatus() == BroadcastStatus.LIVE)
				.filter(condition)
				.map(b -> {
					endLocked(b);
					return true;
				})
				.orElse(false));
		if (Boolean.TRUE.equals(ended)) {
			log.atInfo().setMessage("방송 자동 종료").addKeyValue("broadcastId", broadcastId)
					.addKeyValue("reason", reason).log();
		}
		return Boolean.TRUE.equals(ended);
	}

	/** 종료는 모두 여기를 지난다(소유자 종료 · 웹훅). 잠근 행에서 호출해야 하고, 커밋 뒤 구독자에게 알려진다. */
	private void endLocked(Broadcast broadcast) {
		broadcast.end();
		events.publishEvent(new BroadcastEndedEvent(broadcast.getId()));
	}

	private LiveAccessResponse publisherAccess(LoginUser user, String roomName, BroadcastResponse broadcast) {
		String identity = RoomNames.broadcasterIdentity(user.id());
		return new LiveAccessResponse(tokenIssuer.serverUrl(), roomName, identity,
				tokenIssuer.publisherToken(roomName, identity, user.nickname()), broadcast);
	}

	private static void requireStartable(Broadcast broadcast) {
		switch (broadcast.getStatus()) {
			case LIVE -> throw new BusinessException(ErrorCode.BROADCAST_ALREADY_LIVE);
			case ENDED -> throw new BusinessException(ErrorCode.BROADCAST_ENDED);
			case READY -> {
			}
		}
	}

	private void callLiveKit(Runnable call) {
		try {
			call.run();
		} catch (LiveKitException e) {
			log.error("LiveKit 호출 실패", e);
			throw new BusinessException(ErrorCode.LIVEKIT_UNAVAILABLE);
		}
	}

	private void closeRoomQuietly(String roomName) {
		try {
			roomClient.deleteRoom(roomName);
		} catch (RuntimeException e) {
			log.warn("방 닫기 실패(방송은 종료됨, 빈 방은 LiveKit이 닫는다): room={}", roomName, e);
		}
	}
}
