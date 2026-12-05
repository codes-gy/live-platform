package com.gy.live.broadcast;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.gy.live.support.AuthSupport;
import com.gy.live.support.FakeLiveKitRoomClient;
import com.gy.live.support.IntegrationTest;
import com.jayway.jsonpath.JsonPath;
import io.livekit.server.AccessToken;
import jakarta.servlet.http.Cookie;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

/** 상태 전이(시작 · 종료)에 실제로 병렬 요청을 보내 행 잠금이 한 번만 바꾸는지 확인한다(PostgreSQL). */
@IntegrationTest
class BroadcastConcurrencyTest {

	static final int ROUNDS = 10;

	@Autowired
	MockMvc mockMvc;

	@Autowired
	BroadcastRepository broadcastRepository;

	@Autowired
	FakeLiveKitRoomClient liveKit;

	ExecutorService pool = Executors.newFixedThreadPool(2);
	Cookie owner;

	@BeforeEach
	void setUp() throws Exception {
		liveKit.reset();
		owner = AuthSupport.signupNewUser(mockMvc, "방송주인");
	}

	@AfterEach
	void tearDown() {
		pool.shutdownNow();
	}

	private long newBroadcast() throws Exception {
		String body = mockMvc.perform(post("/api/broadcasts").cookie(owner)
						.contentType(MediaType.APPLICATION_JSON)
						.content("{\"title\":\"동시성\"}"))
				.andReturn().getResponse().getContentAsString();
		return ((Number) JsonPath.read(body, "$.id")).longValue();
	}

	private int start(long id) throws Exception {
		return mockMvc.perform(post("/api/broadcasts/{id}/start", id).cookie(owner)).andReturn().getResponse().getStatus();
	}

	private int ownerEnd(long id) throws Exception {
		return mockMvc.perform(post("/api/broadcasts/{id}/end", id).cookie(owner)).andReturn().getResponse().getStatus();
	}

	private int roomFinished(long id) throws Exception {
		String body = """
				{"event":"room_finished","room":{"name":"broadcast-%d"}}
				""".formatted(id);
		byte[] hash = MessageDigest.getInstance("SHA-256").digest(body.getBytes(StandardCharsets.UTF_8));
		AccessToken token = new AccessToken(IntegrationTest.LIVEKIT_KEY, IntegrationTest.LIVEKIT_SECRET);
		token.setSha256(Base64.getEncoder().encodeToString(hash));
		return mockMvc.perform(post("/api/livekit/webhook").contentType("application/webhook+json").content(body)
				.header(HttpHeaders.AUTHORIZATION, token.toJwt())).andReturn().getResponse().getStatus();
	}

	/** 두 요청을 최대한 같은 순간에 보낸다. */
	private List<Integer> together(Callable<Integer> a, Callable<Integer> b) throws Exception {
		CountDownLatch go = new CountDownLatch(1);
		List<Future<Integer>> futures = new ArrayList<>();
		for (Callable<Integer> call : List.of(a, b)) {
			futures.add(pool.submit(() -> {
				go.await();
				return call.call();
			}));
		}
		go.countDown();
		List<Integer> statuses = new ArrayList<>();
		for (Future<Integer> f : futures) {
			statuses.add(f.get(20, TimeUnit.SECONDS));
		}
		return statuses;
	}

	@Test
	@DisplayName("소유자 종료와 웹훅 종료가 동시에 와도 둘 다 성공하고 ENDED는 한 번만 기록된다")
	void ownerEndAndWebhookEndTogether() throws Exception {
		for (int i = 0; i < ROUNDS; i++) {
			long id = newBroadcast();
			assertThat(start(id)).isEqualTo(200);

			List<Integer> statuses = together(() -> ownerEnd(id), () -> roomFinished(id));

			assertThat(statuses).as("round %d", i).containsExactly(200, 200);
			Broadcast ended = broadcastRepository.findById(id).orElseThrow();
			assertThat(ended.getStatus()).isEqualTo(BroadcastStatus.ENDED);
			assertThat(ended.getEndedAt()).isNotNull();
		}
	}

	@Test
	@DisplayName("시작을 동시에 두 번 눌러도 한 번만 LIVE가 되고 나머지는 409")
	void doubleStart() throws Exception {
		for (int i = 0; i < ROUNDS; i++) {
			long id = newBroadcast();

			List<Integer> statuses = together(() -> start(id), () -> start(id));

			assertThat(statuses).as("round %d", i).containsExactlyInAnyOrder(200, 409);
			assertThat(broadcastRepository.findById(id).orElseThrow().getStatus()).isEqualTo(BroadcastStatus.LIVE);
		}
	}
}
