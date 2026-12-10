package com.gy.live.recording;

import static org.assertj.core.api.Assertions.assertThat;

import com.gy.live.broadcast.Broadcast;
import com.gy.live.broadcast.BroadcastRepository;
import com.gy.live.support.FakeLiveKitRecorder;
import com.gy.live.support.IntegrationTest;
import com.gy.live.user.User;
import com.gy.live.user.UserRepository;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import livekit.LivekitEgress.EgressInfo;
import livekit.LivekitEgress.EgressStatus;
import livekit.LivekitEgress.FileInfo;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * egress_ended 웹훅을 못 받아 RECORDING으로 남은 녹화를 LiveKit Egress 상태 조회로 정리한다.
 * 타이머 대신 reconcileStale()을 직접 부른다. LiveKit은 가짜(FakeLiveKitRecorder)라 실제 호출은 없다.
 */
@IntegrationTest
class RecordingReconcileTest {

	private static final Duration STALE_AFTER = Duration.ofHours(6);

	@Autowired
	RecordingService recordingService;

	@Autowired
	RecordingRepository recordingRepository;

	@Autowired
	BroadcastRepository broadcastRepository;

	@Autowired
	UserRepository userRepository;

	@Autowired
	FakeLiveKitRecorder recorder;

	@Autowired
	JdbcTemplate jdbc;

	Broadcast broadcast;

	@BeforeEach
	void setUp() {
		recorder.reset();
		// 다른 테스트가 남긴 녹화 중 행이 이 테스트의 정리 대상에 섞이지 않게 한다
		jdbc.update("update recordings set status = 'FAILED', ended_at = now() where status = 'RECORDING'");
		User owner = userRepository.save(new User(UUID.randomUUID() + "@example.com", "hash", "방송주인"));
		broadcast = broadcastRepository.save(new Broadcast(owner, "녹화 정리", null));
	}

	private Recording recordingStartedAgo(Duration age) {
		Recording recording = recordingRepository.saveAndFlush(Recording.started(broadcast, "EG_" + UUID.randomUUID(),
				"recordings/broadcast-%d/start.mp4".formatted(broadcast.getId())));
		jdbc.update("update recordings set created_at = ? where id = ?", Timestamp.from(Instant.now().minus(age)),
				recording.getId());
		return recording;
	}

	private Recording stale() {
		return recordingStartedAgo(Duration.ofHours(7));
	}

	private Recording reload(Recording recording) {
		return recordingRepository.findById(recording.getId()).orElseThrow();
	}

	private static EgressInfo egress(Recording recording, EgressStatus status, String error, String uploadedKey) {
		EgressInfo.Builder info = EgressInfo.newBuilder().setEgressId(recording.getEgressId()).setStatus(status)
				.setError(error);
		if (uploadedKey != null) {
			info.addFileResults(FileInfo.newBuilder().setFilename(uploadedKey)
					.setDuration(65_000_000_000L).setSize(1_048_576L));
		}
		return info.build();
	}

	@Test
	void 오래된_녹화가_LiveKit에서_완료됐으면_파일_정보를_저장하고_READY로_바꾼다() {
		Recording recording = stale();
		recorder.putEgress(egress(recording, EgressStatus.EGRESS_COMPLETE, "", "recordings/final.mp4"));

		int resolved = recordingService.reconcileStale(STALE_AFTER);

		Recording after = reload(recording);
		assertThat(resolved).isEqualTo(1);
		assertThat(after.getStatus()).isEqualTo(RecordingStatus.READY);
		assertThat(after.getObjectKey()).isEqualTo("recordings/final.mp4");
		assertThat(after.getDurationMs()).isEqualTo(65_000L);
		assertThat(after.getSizeBytes()).isEqualTo(1_048_576L);
		assertThat(after.getEndedAt()).isNotNull();
	}

	@Test
	void 오래된_녹화가_LiveKit에서_실패했으면_오류와_함께_FAILED로_바꾼다() {
		Recording recording = stale();
		recorder.putEgress(egress(recording, EgressStatus.EGRESS_FAILED, "upload failed", null));

		recordingService.reconcileStale(STALE_AFTER);

		Recording after = reload(recording);
		assertThat(after.getStatus()).isEqualTo(RecordingStatus.FAILED);
		assertThat(after.getErrorMessage()).isEqualTo("upload failed");
	}

	@Test
	void 시간_한도로_끝났어도_파일이_올라갔으면_READY로_바꾼다() {
		// LiveKit Cloud 문서: 시간 한도에 닿으면 LIMIT_REACHED로 끝나지만 녹화 데이터는 출력 대상에 그대로 보낸다
		Recording recording = stale();
		recorder.putEgress(egress(recording, EgressStatus.EGRESS_LIMIT_REACHED, "", "recordings/limit.mp4"));

		recordingService.reconcileStale(STALE_AFTER);

		Recording after = reload(recording);
		assertThat(after.getStatus()).isEqualTo(RecordingStatus.READY);
		assertThat(after.getObjectKey()).isEqualTo("recordings/limit.mp4");
	}

	@Test
	void 시간_한도로_끝났는데_파일이_없으면_FAILED로_바꾼다() {
		Recording recording = stale();
		recorder.putEgress(egress(recording, EgressStatus.EGRESS_LIMIT_REACHED, "", null));

		recordingService.reconcileStale(STALE_AFTER);

		assertThat(reload(recording).getStatus()).isEqualTo(RecordingStatus.FAILED);
	}

	@Test
	void 정리_기준_시간_기본값은_파일_녹화_시간_한도_3시간에_여유_1시간을_더한_4시간이다(
			@Value("${app.recording.stale-after}") Duration configured) {
		assertThat(configured).isEqualTo(Duration.ofHours(4));
	}

	@Test
	void LiveKit에_녹화_작업이_없으면_FAILED로_바꾼다() {
		Recording recording = stale();

		recordingService.reconcileStale(STALE_AFTER);

		Recording after = reload(recording);
		assertThat(after.getStatus()).isEqualTo(RecordingStatus.FAILED);
		assertThat(after.getErrorMessage()).contains("LiveKit");
	}

	@Test
	void LiveKit에서_아직_녹화_중이면_그대로_둔다() {
		Recording recording = stale();
		recorder.putEgress(egress(recording, EgressStatus.EGRESS_ACTIVE, "", null));

		int resolved = recordingService.reconcileStale(STALE_AFTER);

		assertThat(resolved).isZero();
		assertThat(reload(recording).getStatus()).isEqualTo(RecordingStatus.RECORDING);
	}

	@Test
	void 기준_시간이_지나지_않은_녹화는_조회하지_않는다() {
		Recording recording = recordingStartedAgo(Duration.ofHours(1));

		recordingService.reconcileStale(STALE_AFTER);

		assertThat(recorder.lookups()).isZero();
		assertThat(reload(recording).getStatus()).isEqualTo(RecordingStatus.RECORDING);
	}

	@Test
	void 이미_끝난_녹화는_조회하지도_바꾸지도_않는다() {
		Recording recording = stale();
		jdbc.update("update recordings set status = 'READY', ended_at = now() where id = ?", recording.getId());

		recordingService.reconcileStale(STALE_AFTER);

		assertThat(recorder.lookups()).isZero();
		assertThat(reload(recording).getStatus()).isEqualTo(RecordingStatus.READY);
	}

	@Test
	void LiveKit_조회에_실패하면_그_실행은_접고_아무것도_바꾸지_않는다() {
		Recording first = stale();
		Recording second = stale();
		recorder.failLookup = true;

		int resolved = recordingService.reconcileStale(STALE_AFTER);

		assertThat(resolved).isZero();
		assertThat(recorder.lookups()).as("첫 조회 실패 뒤 나머지는 다음 주기로").isEqualTo(1);
		assertThat(reload(first).getStatus()).isEqualTo(RecordingStatus.RECORDING);
		assertThat(reload(second).getStatus()).isEqualTo(RecordingStatus.RECORDING);
	}

	@Test
	void 조회하는_사이_웹훅이_먼저_끝냈으면_정리는_건드리지_않는다() {
		Recording recording = stale();
		recorder.putEgress(egress(recording, EgressStatus.EGRESS_FAILED, "late", null));
		// 조회와 반영 사이에 웹훅이 먼저 READY로 바꾼 경우: 잠근 뒤 다시 보고 그대로 둔다
		recorder.beforeLookup = () -> jdbc.update(
				"update recordings set status = 'READY', ended_at = now() where id = ?", recording.getId());

		int resolved = recordingService.reconcileStale(STALE_AFTER);

		assertThat(resolved).isZero();
		assertThat(reload(recording).getStatus()).isEqualTo(RecordingStatus.READY);
	}

	@Test
	void 서버_두_대가_동시에_정리해도_한_번만_반영된다() throws Exception {
		Recording recording = stale();
		recorder.putEgress(egress(recording, EgressStatus.EGRESS_COMPLETE, "", "recordings/final.mp4"));
		// 두 실행이 모두 대상 조회 · LiveKit 조회까지 마친 뒤에 반영하게 맞춘다
		CyclicBarrier bothLookedUp = new CyclicBarrier(2);
		recorder.beforeLookup = () -> {
			try {
				bothLookedUp.await(5, TimeUnit.SECONDS);
			} catch (Exception e) {
				throw new IllegalStateException(e);
			}
		};

		ExecutorService pool = Executors.newFixedThreadPool(2);
		try {
			Future<Integer> a = pool.submit(() -> recordingService.reconcileStale(STALE_AFTER));
			Future<Integer> b = pool.submit(() -> recordingService.reconcileStale(STALE_AFTER));
			int total = a.get(10, TimeUnit.SECONDS) + b.get(10, TimeUnit.SECONDS);

			assertThat(recorder.lookups()).as("둘 다 LiveKit을 조회했다").isEqualTo(2);
			assertThat(total).as("반영은 한 번").isEqualTo(1);
		} finally {
			pool.shutdownNow();
		}
		assertThat(reload(recording).getStatus()).isEqualTo(RecordingStatus.READY);
	}
}
