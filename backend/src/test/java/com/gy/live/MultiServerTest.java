package com.gy.live;

import static org.assertj.core.api.Assertions.assertThat;

import com.gy.live.broadcast.BroadcastLiveService;
import com.gy.live.comment.CommentService;
import com.gy.live.comment.dto.CommentRequest;
import com.gy.live.livekit.RoomNames;
import com.gy.live.support.FakeLiveKitRoomClient;
import com.gy.live.support.LiveServer;
import com.gy.live.support.LiveServer.Stream;
import com.gy.live.user.UserRepository;
import java.net.http.HttpResponse;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** 같은 PostgreSQL, Redis에 붙은 서버 두 대를 실제 HTTP로 부른다. */
class MultiServerTest {

	static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18-alpine");
	static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

	static LiveServer a;
	static LiveServer b;

	@BeforeAll
	static void startServers() throws Exception {
		POSTGRES.start();
		REDIS.start();
		String redisUrl = "redis://" + REDIS.getHost() + ":" + REDIS.getMappedPort(6379);
		a = LiveServer.start(POSTGRES, redisUrl);
		b = LiveServer.start(POSTGRES, redisUrl);
		awaitSubscribedServers(2);
	}

	@AfterAll
	static void stopServers() {
		a.close();
		b.close();
		REDIS.stop();
		POSTGRES.stop();
	}

	private static String redisCli(String... args) throws Exception {
		List<String> command = new ArrayList<>(List.of("redis-cli"));
		command.addAll(List.of(args));
		return REDIS.execInContainer(command.toArray(String[]::new)).getStdout().strip();
	}

	private static int subscribedServers() throws Exception {
		return (int) redisCli("CLIENT", "LIST", "TYPE", "PUBSUB").lines().filter(line -> line.contains("psub=1")).count();
	}

	private static void awaitSubscribedServers(int expected) throws Exception {
		for (int i = 0; i < 100 && subscribedServers() != expected; i++) {
			Thread.sleep(100);
		}
		// 처음 구독한 뒤의 "다시 받기" 처리까지 끝나게 한다
		Thread.sleep(200);
	}

	/** 다른 테스트의 횟수와 섞이지 않게 매번 다른 IP를 쓴다. */
	private static String newIp() {
		ThreadLocalRandom random = ThreadLocalRandom.current();
		return "10.%d.%d.%d".formatted(random.nextInt(256), random.nextInt(256), random.nextInt(1, 255));
	}

	private static String newEmail() {
		return UUID.randomUUID() + "@example.com";
	}

	private static int count(String text, String part) {
		return text.split(java.util.regex.Pattern.quote(part), -1).length - 1;
	}

	/** 모두 준비된 뒤 한꺼번에 부른다. */
	private static List<Integer> together(List<Callable<HttpResponse<String>>> calls) throws Exception {
		CountDownLatch go = new CountDownLatch(1);
		try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
			List<Future<Integer>> results = calls.stream().map(call -> pool.submit(() -> {
				go.await();
				return call.call().statusCode();
			})).toList();
			go.countDown();
			List<Integer> statuses = new ArrayList<>();
			for (Future<Integer> result : results) {
				statuses.add(result.get());
			}
			return statuses;
		}
	}

	@Nested
	@DisplayName("댓글 이벤트 전달")
	class Relay {

		@Test
		void 다른_서버의_시청자도_작성_수정_삭제를_한_번씩만_받는다() throws Exception {
			String token = a.signup();
			long id = a.startBroadcast(token);
			try (Stream onA = a.subscribe(id, newIp()); Stream onB = b.subscribe(id, newIp())) {
				long commentId = LiveServer.idOf(a.comment(id, token, "서버를 건너는 댓글"));
				String path = "/api/broadcasts/" + id + "/comments/" + commentId;
				a.send("PATCH", path, token, null, "{\"content\":\"고친 댓글\"}");
				a.send("DELETE", path, token, null, "");
				// 뒤에 쓴 댓글까지 왔으면 앞의 중복도 이미 왔어야 한다
				b.comment(id, token, "마지막");

				for (Stream stream : List.of(onA, onB)) {
					stream.await("\"content\":\"마지막\"");
					stream.await("event:comment-deleted\ndata:{\"id\":" + commentId + "}");
					assertThat(count(stream.received(), "\"content\":\"서버를 건너는 댓글\"")).isEqualTo(1);
					assertThat(count(stream.received(), "event:comment-updated\n")).isEqualTo(1);
					assertThat(count(stream.received(), "event:comment-deleted\n")).isEqualTo(1);
					assertThat(count(stream.received(), "\"content\":\"마지막\"")).isEqualTo(1);
				}
				assertThat(onB.received().indexOf("event:comment\n"))
						.isLessThan(onB.received().indexOf("event:comment-updated\n"));
				assertThat(onB.received().indexOf("event:comment-updated\n"))
						.isLessThan(onB.received().indexOf("event:comment-deleted\n"));
			}
		}

		@Test
		void 커밋된_뒤에만_보내고_되돌린_댓글은_보내지_않는다() throws Exception {
			String email = newEmail();
			String token = a.signup(email);
			long userId = a.bean(UserRepository.class).findByEmail(email).orElseThrow().getId();
			long id = a.startBroadcast(token);
			CommentService comments = a.bean(CommentService.class);
			TransactionTemplate tx = a.bean(TransactionTemplate.class);
			try (Stream onB = b.subscribe(id, newIp())) {
				tx.executeWithoutResult(status -> {
					comments.create(userId, id, new CommentRequest("되돌린 댓글"));
					status.setRollbackOnly();
				});
				tx.executeWithoutResult(status -> {
					comments.create(userId, id, new CommentRequest("커밋한 댓글"));
					sleep(300);
					assertThat(onB.received()).doesNotContain("event:comment");
				});

				onB.await("커밋한 댓글");
				assertThat(onB.received()).doesNotContain("되돌린 댓글");
			}
		}

		@Test
		void 방송이_끝나면_다른_서버의_시청자도_ended를_받고_연결이_닫힌다() throws Exception {
			String token = a.signup();
			long id = a.startBroadcast(token);
			try (Stream onB = b.subscribe(id, newIp())) {
				a.send("POST", "/api/broadcasts/" + id + "/end", token, null, "");

				onB.await("event:ended\ndata:{\"broadcastId\":" + id + "}");
				assertThat(onB.closedWithin(3_000)).isTrue();
			}
		}

		@Test
		void 구독이_끊겼다_살아나면_시청자_연결을_닫아_목록을_다시_받게_한다() throws Exception {
			String token = a.signup();
			long id = a.startBroadcast(token);
			try (Stream onB = b.subscribe(id, newIp())) {
				redisCli("CLIENT", "KILL", "TYPE", "pubsub");

				assertThat(onB.closedWithin(15_000)).as("다시 구독한 뒤 연결을 닫는다").isTrue();
			}
			awaitSubscribedServers(2);
			try (Stream again = b.subscribe(id, newIp())) {
				a.comment(id, token, "다시 이어진 댓글");
				again.await("다시 이어진 댓글");
			}
		}
	}

	@Nested
	@DisplayName("로그인 실패 제한")
	class Login {

		@Test
		void 계정_실패를_두_서버에서_합쳐_세고_한도에_닿으면_맞는_비밀번호도_429() throws Exception {
			String email = newEmail();
			a.signup(email);
			for (int i = 0; i < 10; i++) {
				assertThat((i % 2 == 0 ? a : b).login(email, "wrong-password", newIp()).statusCode()).isEqualTo(401);
			}

			for (LiveServer server : List.of(a, b)) {
				HttpResponse<String> blocked = server.login(" " + email.toUpperCase() + " ", "password123", newIp());
				assertThat(blocked.statusCode()).isEqualTo(429);
				assertThat(Long.parseLong(blocked.headers().firstValue("Retry-After").orElseThrow()))
						.isBetween(800L, 900L);
				assertThat(blocked.body()).contains("TOO_MANY_LOGIN_ATTEMPTS",
						"로그인 시도가 너무 많습니다. 15분 뒤에 다시 시도해 주세요.");
				assertThat(blocked.headers().firstValue("Set-Cookie")).isEmpty();
			}
		}

		@Test
		void 두_서버에_동시에_몰려도_비밀번호를_한도만큼만_확인한다() throws Exception {
			String email = newEmail();
			a.signup(email);
			List<Integer> statuses = together(IntStream.range(0, 40)
					.<Callable<HttpResponse<String>>>mapToObj(i ->
							() -> (i % 2 == 0 ? a : b).login(email, "wrong-password", newIp()))
					.toList());

			assertThat(statuses).filteredOn(status -> status == 401).hasSize(10);
			assertThat(statuses).filteredOn(status -> status == 429).hasSize(30);
		}

		@Test
		void 성공은_세지_않아_같은_IP에서_여럿이_로그인해도_막히지_않는다() throws Exception {
			String email = newEmail();
			a.signup(email);
			String sharedIp = newIp();

			for (int i = 0; i < 110; i++) {
				assertThat(a.login(email, "password123", sharedIp).statusCode()).isEqualTo(200);
			}
		}

		@Test
		void 한_계정이_막혀도_같은_IP의_다른_계정은_로그인된다() throws Exception {
			String sharedIp = newIp();
			String blocked = newEmail();
			String neighbor = newEmail();
			a.signup(neighbor);
			for (int i = 0; i < 11; i++) {
				a.login(blocked, "wrong-password", sharedIp);
			}

			assertThat(a.login(blocked, "wrong-password", sharedIp).statusCode()).isEqualTo(429);
			assertThat(b.login(neighbor, "password123", sharedIp).statusCode()).isEqualTo(200);
		}

		@Test
		void 계정을_바꿔_가며_틀려도_IP_한도에서_막힌다_앞에_적은_가짜_주소는_소용없다() throws Exception {
			String ip = newIp();
			for (int i = 0; i < 100; i++) {
				String forged = newIp() + ", " + ip;
				assertThat((i % 2 == 0 ? a : b).login(newEmail(), "wrong-password", forged).statusCode())
						.isEqualTo(401);
			}

			assertThat(a.login(newEmail(), "wrong-password", newIp() + ", " + ip).statusCode()).isEqualTo(429);
			assertThat(a.login(newEmail(), "wrong-password", newIp()).statusCode()).as("다른 IP").isEqualTo(401);
		}

		@Test
		void 로그인에_성공하면_그_계정의_실패_횟수를_지운다() throws Exception {
			String email = newEmail();
			a.signup(email);
			for (int round = 0; round < 2; round++) {
				for (int i = 0; i < 9; i++) {
					assertThat(a.login(email, "wrong-password", newIp()).statusCode()).isEqualTo(401);
				}
				assertThat(b.login(email, "password123", newIp()).statusCode()).isEqualTo(200);
			}
		}
	}

	@Nested
	@DisplayName("댓글 작성, 스트림 연결 제한")
	class CommentLimits {

		@Test
		void 한_사람의_댓글은_두_서버를_합쳐_한도까지만_저장된다() throws Exception {
			String token = a.signup();
			String neighbor = a.signup();
			long id = a.startBroadcast(a.signup());

			List<Integer> statuses = together(IntStream.range(0, 30)
					.<Callable<HttpResponse<String>>>mapToObj(i ->
							() -> (i % 2 == 0 ? a : b).comment(id, token, "도배" + i))
					.toList());

			assertThat(statuses).filteredOn(status -> status == 201).hasSize(10);
			assertThat(statuses).filteredOn(status -> status == 429).hasSize(20);
			Integer saved = a.bean(JdbcTemplate.class)
					.queryForObject("select count(*) from comments where broadcast_id = ?", Integer.class, id);
			assertThat(saved).isEqualTo(10);
			HttpResponse<String> blocked = a.comment(id, token, "또");
			assertThat(Long.parseLong(blocked.headers().firstValue("Retry-After").orElseThrow())).isBetween(1L, 30L);
			assertThat(blocked.body()).contains("TOO_MANY_COMMENTS").containsPattern(
					"댓글을 너무 빠르게 쓰고 있습니다\\. \\d+초 뒤에 다시 시도해 주세요\\.");
			assertThat(a.comment(id, neighbor, "다른 사람").statusCode()).isEqualTo(201);
		}

		@Test
		void 같은_IP의_스트림은_두_서버를_합쳐_한도까지만_열리고_닫으면_자리가_난다() throws Exception {
			String ip = newIp();
			String token = a.signup();
			long id = a.startBroadcast(token);
			try (Stream first = a.subscribe(id, ip); Stream second = b.subscribe(id, ip);
					Stream third = a.subscribe(id, ip); Stream blocked = b.subscribe(id, ip);
					Stream otherIp = b.subscribe(id, newIp())) {
				assertThat(List.of(first.status(), second.status(), third.status())).containsOnly(200);
				assertThat(blocked.status()).isEqualTo(429);
				assertThat(otherIp.status()).isEqualTo(200);

				a.send("POST", "/api/broadcasts/" + id + "/end", token, null, "");
				first.await("event:ended");
				second.await("event:ended");
				third.await("event:ended");
				assertThat(third.closedWithin(3_000)).isTrue();
			}
			long next = a.startBroadcast(token);
			try (Stream again = b.subscribe(next, ip)) {
				assertThat(again.status()).isEqualTo(200);
			}
		}
	}

	@Test
	void 방송자_이탈을_두_서버가_함께_확인해도_한_번만_종료한다() throws Exception {
		long id = a.startBroadcast(a.signup());
		a.bean(JdbcTemplate.class).update("update broadcasts set started_at = now() - interval '1 hour' where id = ?", id);
		try (Stream onA = a.subscribe(id, newIp()); Stream onB = b.subscribe(id, newIp())) {
			// 웹훅을 받은 서버가 예약을 잃어도(재시작) 주기 정리가 어느 서버에서든 마무리한다
			a.bean(BroadcastLiveService.class).reconcileLive();
			b.bean(BroadcastLiveService.class).reconcileLive();

			onA.await("event:ended");
			onB.await("event:ended");
		}
		Thread.sleep(Duration.ofMillis(500));
		String room = RoomNames.of(id);
		assertThat(IntStream.of(
				(int) a.bean(FakeLiveKitRoomClient.class).deletedRooms.stream().filter(room::equals).count(),
				(int) b.bean(FakeLiveKitRoomClient.class).deletedRooms.stream().filter(room::equals).count()).sum())
				.isEqualTo(1);
	}

	@Test
	void 두_서버가_이탈을_나눠_받아도_마지막_이탈부터_유예를_센다() throws Exception {
		long id = a.startBroadcast(a.signup());
		JdbcTemplate jdbc = a.bean(JdbcTemplate.class);
		Long ownerId = jdbc.queryForObject("select owner_id from broadcasts where id = ?", Long.class, id);
		String identity = RoomNames.broadcasterIdentity(ownerId);

		a.bean(BroadcastLiveService.class).onParticipantLeft(RoomNames.of(id), identity);
		Thread.sleep(50);
		Instant lastLeft = Instant.now();
		b.bean(BroadcastLiveService.class).onParticipantLeft(RoomNames.of(id), identity);

		long deadline = System.currentTimeMillis() + 5_000;
		Timestamp endedAt = null;
		while (endedAt == null && System.currentTimeMillis() < deadline) {
			Thread.sleep(50);
			endedAt = jdbc.queryForObject("select ended_at from broadcasts where id = ?", Timestamp.class, id);
		}
		assertThat(endedAt).isNotNull();
		assertThat(endedAt.toInstant()).isAfterOrEqualTo(lastLeft.plusMillis(200));
	}

	private static void sleep(long millis) {
		try {
			Thread.sleep(millis);
		} catch (InterruptedException e) {
			throw new IllegalStateException(e);
		}
	}
}
