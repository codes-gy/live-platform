package com.gy.live.recording;

import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * egress_ended 웹훅을 못 받아 오래 RECORDING으로 남은 녹화를 주기적으로 LiveKit Egress 상태 조회로 정리한다.
 * 로직은 {@link RecordingService#reconcileStale}. 반영은 행 잠금 안에서 상태를 다시 보고 하므로 서버가 여러 대여도 한 번만 바뀐다.
 */
@Component
class RecordingReconcileScheduler {

	private final RecordingService recordingService;
	private final Duration staleAfter;

	RecordingReconcileScheduler(RecordingService recordingService,
			@Value("${app.recording.stale-after:4h}") Duration staleAfter) {
		this.recordingService = recordingService;
		this.staleAfter = staleAfter;
	}

	@Scheduled(fixedDelayString = "${app.recording.reconcile-interval:10m}",
			initialDelayString = "${app.recording.reconcile-interval:10m}")
	void run() {
		recordingService.reconcileStale(staleAfter);
	}
}
