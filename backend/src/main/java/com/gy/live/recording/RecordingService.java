package com.gy.live.recording;

import com.gy.live.broadcast.BroadcastRepository;
import com.gy.live.broadcast.BroadcastStartedEvent;
import com.gy.live.global.error.BusinessException;
import com.gy.live.global.error.ErrorCode;
import com.gy.live.global.web.PageResponse;
import com.gy.live.livekit.LiveKitRecorder;
import com.gy.live.livekit.RoomNames;
import com.gy.live.recording.dto.RecordingResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Optional;
import livekit.LivekitEgress.EgressInfo;
import livekit.LivekitEgress.EgressStatus;
import livekit.LivekitEgress.FileInfo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.domain.Limit;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 녹화: 방송이 시작되면 LiveKit Egress로 방 녹화를 걸고(R2에 MP4), egress_ended 웹훅으로 결과를 저장한다.
 * 녹화는 부가 기능이라 시작에 실패해도 방송은 그대로 진행하고 녹화만 FAILED로 남긴다.
 */
@Service
public class RecordingService {

	private static final Logger log = LoggerFactory.getLogger(RecordingService.class);
	static final int MAX_PAGE_SIZE = 50;
	private static final int RECONCILE_BATCH = 50;
	private static final String EGRESS_NOT_FOUND = "LiveKit에서 녹화 작업을 찾지 못했습니다(종료 알림 유실)";
	private static final DateTimeFormatter KEY_TIME = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC);
	private static final long NANOS_PER_MILLI = 1_000_000L;

	private final RecordingRepository recordingRepository;
	private final BroadcastRepository broadcastRepository;
	private final LiveKitRecorder recorder;
	private final RecordingStorage storage;
	private final TaskScheduler scheduler;
	private final TransactionTemplate tx;

	public RecordingService(RecordingRepository recordingRepository, BroadcastRepository broadcastRepository,
			LiveKitRecorder recorder, RecordingStorage storage,
			@Qualifier("liveTaskScheduler") TaskScheduler scheduler, TransactionTemplate tx) {
		this.recordingRepository = recordingRepository;
		this.broadcastRepository = broadcastRepository;
		this.recorder = recorder;
		this.storage = storage;
		this.scheduler = scheduler;
		this.tx = tx;
	}

	/** 방송 시작이 커밋된 뒤, 시작 응답을 늦추지 않게 따로 녹화를 건다. */
	@TransactionalEventListener
	public void onBroadcastStarted(BroadcastStartedEvent event) {
		if (!recorder.enabled()) {
			return;
		}
		scheduler.schedule(() -> startRecording(event.broadcastId()), Instant.now());
	}

	void startRecording(Long broadcastId) {
		String objectKey = "recordings/broadcast-%d/%s.mp4".formatted(broadcastId, KEY_TIME.format(Instant.now()));
		String egressId = null;
		String error = null;
		try {
			egressId = recorder.startRoomRecording(RoomNames.of(broadcastId), objectKey);
		} catch (RuntimeException e) {
			log.warn("녹화 시작 실패(방송은 계속): broadcast={}", broadcastId, e);
			error = "녹화를 시작하지 못했습니다: " + e.getMessage();
		}
		String startedEgress = egressId;
		String startError = error;
		tx.executeWithoutResult(status -> broadcastRepository.findById(broadcastId).ifPresent(broadcast ->
				recordingRepository.save(startedEgress != null
						? Recording.started(broadcast, startedEgress, objectKey)
						: Recording.failedToStart(broadcast, objectKey, startError))));
	}

	/** 웹훅 egress_ended: 파일이 올라갔으면 READY, 아니면 FAILED. 같은 알림이 반복돼도 결과가 같다. */
	@Transactional
	public void onEgressEnded(EgressInfo info) {
		recordingRepository.findForUpdateByEgressId(info.getEgressId()).ifPresentOrElse(
				recording -> applyEnded(recording, info),
				() -> log.info("알 수 없는 녹화 종료 알림: egress={}", info.getEgressId()));
	}

	/**
	 * egress_ended 웹훅을 못 받아(웹훅 유실 · 서버 재시작 · 야간 정지) 시작한 지 olderThan이 지났는데 RECORDING으로 남은
	 * 녹화를 LiveKit Egress 상태 조회로 마무리한다. 끝났으면 웹훅과 같은 규칙으로 READY · FAILED, LiveKit에 작업이 없으면
	 * FAILED, 아직 진행 중이면 그대로 둔다. LiveKit 조회는 트랜잭션 밖에서 하고, 반영은 행을 잠근 뒤 여전히 RECORDING일 때만
	 * 하므로 서버가 여러 대이거나 웹훅과 겹쳐도 한 번만 바뀐다. LiveKit을 못 부르면 그 실행은 접는다. 마무리한 건수를 돌려준다.
	 */
	public int reconcileStale(Duration olderThan) {
		if (!recorder.enabled()) {
			return 0;
		}
		List<String> egressIds = recordingRepository.findRecordingEgressIds(Instant.now().minus(olderThan),
				Limit.of(RECONCILE_BATCH));
		int resolved = 0;
		for (String egressId : egressIds) {
			Optional<EgressInfo> found;
			try {
				found = recorder.findEgress(egressId);
			} catch (RuntimeException e) {
				log.warn("멈춘 녹화 정리 중단: LiveKit 조회 실패. 다음 주기에 다시", e);
				return resolved;
			}
			if (Boolean.TRUE.equals(tx.execute(status -> applyLookup(egressId, found)))) {
				resolved++;
			}
		}
		return resolved;
	}

	/** 조회 결과를 반영했으면 true. 이미 끝났거나(웹훅 · 다른 서버) LiveKit에서 아직 진행 중이면 false. */
	private boolean applyLookup(String egressId, Optional<EgressInfo> found) {
		Recording recording = recordingRepository.findForUpdateByEgressId(egressId).orElse(null);
		if (recording == null || recording.getStatus() != RecordingStatus.RECORDING) {
			return false;
		}
		if (found.isEmpty()) {
			recording.fail(EGRESS_NOT_FOUND);
			log.warn("멈춘 녹화를 실패로 정리: recording={}, LiveKit에 작업 없음", recording.getId());
			return true;
		}
		EgressInfo info = found.get();
		if (!isFinished(info.getStatus())) {
			log.info("오래된 녹화가 아직 진행 중: recording={}, status={}", recording.getId(), info.getStatus());
			return false;
		}
		log.info("종료 알림을 못 받은 녹화를 LiveKit 조회로 정리: recording={}", recording.getId());
		applyEnded(recording, info);
		return true;
	}

	private static boolean isFinished(EgressStatus status) {
		return switch (status) {
			case EGRESS_COMPLETE, EGRESS_FAILED, EGRESS_ABORTED, EGRESS_LIMIT_REACHED -> true;
			default -> false;
		};
	}

	/**
	 * 잠근 행에 끝난 녹화 작업의 결과를 반영한다(웹훅 · 정리 작업 공통).
	 * LIMIT_REACHED도 파일이 올라갔으면 READY다: LiveKit Cloud 문서(Quotas and limits → Egress time limits)에 따르면
	 * 시간 한도에 닿아 끝나도 녹화 데이터는 출력 대상(R2)에 그대로 보낸다.
	 */
	private void applyEnded(Recording recording, EgressInfo info) {
		List<FileInfo> files = info.getFileResultsList();
		boolean uploaded = info.getStatus() == EgressStatus.EGRESS_COMPLETE
				|| info.getStatus() == EgressStatus.EGRESS_LIMIT_REACHED;
		if (uploaded && !files.isEmpty()) {
			FileInfo file = files.getFirst();
			recording.complete(file.getFilename(), file.getDuration() / NANOS_PER_MILLI, file.getSize());
			log.info("녹화 완료: recording={}, {}ms, {}bytes", recording.getId(), recording.getDurationMs(),
					recording.getSizeBytes());
		} else {
			String error = info.getError().isBlank() ? info.getStatus().name() : info.getError();
			recording.fail(error);
			log.warn("녹화 실패: recording={}, {}", recording.getId(), error);
		}
	}

	/** 누구나. 재생할 수 있는 녹화만 최신순. */
	@Transactional(readOnly = true)
	public PageResponse<RecordingResponse> list(int page, int size) {
		PageRequest pageable = PageRequest.of(Math.max(page, 0), Math.clamp(size, 1, MAX_PAGE_SIZE),
				Sort.by(Sort.Direction.DESC, "id"));
		return PageResponse.of(recordingRepository.findReady(pageable), RecordingResponse::summary);
	}

	/** 누구나. 재생할 수 있으면 서명된 재생 주소를 함께 준다. */
	@Transactional(readOnly = true)
	public RecordingResponse get(Long recordingId) {
		Recording recording = recordingRepository.findWithBroadcastById(recordingId)
				.orElseThrow(() -> new BusinessException(ErrorCode.RECORDING_NOT_FOUND));
		return RecordingResponse.of(recording, recording.isReady() ? storage.playbackUrl(recording.getObjectKey()) : null);
	}

	/** 누구나. 한 방송의 녹화(녹화 중 · 실패 포함) 최신순. */
	@Transactional(readOnly = true)
	public List<RecordingResponse> ofBroadcast(Long broadcastId) {
		if (!broadcastRepository.existsById(broadcastId)) {
			throw new BusinessException(ErrorCode.BROADCAST_NOT_FOUND);
		}
		return recordingRepository.findByBroadcastIdOrderByIdDesc(broadcastId).stream()
				.map(RecordingResponse::summary).toList();
	}
}
