package com.gy.live;

import static org.assertj.core.api.Assertions.assertThat;

import com.gy.live.support.LiveServer;
import com.gy.live.support.LiveServer.Stream;
import java.net.ServerSocket;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** Redis가 없거나 중간에 멈춰도 로그인과 댓글은 되고, 돌아오면 다시 함께 쓴다. */
class RedisOutageTest {

	@Test
	void Redis_없이_떠도_동작하고_Redis가_오면_이어지고_멈추면_다시_혼자_동작한다() throws Exception {
		int port;
		try (ServerSocket free = new ServerSocket(0)) {
			port = free.getLocalPort();
		}
		try (PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:18-alpine");
				GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379)) {
			redis.setPortBindings(List.of(port + ":6379"));
			postgres.start();
			try (LiveServer a = LiveServer.start(postgres, "redis://localhost:" + port);
					LiveServer b = LiveServer.start(postgres, "redis://localhost:" + port)) {
				String token = a.signup();
				long id = a.startBroadcast(token);

				worksAlone(a, id, token);

				redis.start();
				awaitDelivery(a, b, id);

				// 연결은 살아 있는데 응답만 없는 경우
				redis.getDockerClient().pauseContainerCmd(redis.getContainerId()).exec();
				worksAlone(a, id, a.signup());
				redis.getDockerClient().unpauseContainerCmd(redis.getContainerId()).exec();
				awaitDelivery(a, b, id);

				redis.stop();
				worksAlone(a, id, a.signup());
			}
		}
	}

	/** 이 서버의 시청자는 댓글을 받고, 로그인 제한도 이 서버 안에서는 걸린다. */
	private static void worksAlone(LiveServer server, long id, String token) throws Exception {
		String email = UUID.randomUUID() + "@example.com";
		server.signup(email);
		try (Stream stream = server.subscribe(id, "10.0.0.1")) {
			assertThat(server.comment(id, token, "혼자 " + email).statusCode()).isEqualTo(201);
			stream.await("혼자 " + email);
		}
		assertThat(server.login(email, "password123", "10.0.0.1").statusCode()).isEqualTo(200);
		for (int i = 0; i < 10; i++) {
			assertThat(server.login(email, "wrong-password", "10.0.0.1").statusCode()).isEqualTo(401);
		}
		assertThat(server.login(email, "password123", "10.0.0.1").statusCode()).isEqualTo(429);
	}

	/** 다시 구독하는 데 몇 초 걸린다. 그 사이 연결이 닫힐 수 있어 브라우저처럼 다시 붙는다. */
	private static void awaitDelivery(LiveServer from, LiveServer to, long id) throws Exception {
		for (int i = 0; i < 20; i++) {
			try (Stream stream = to.subscribe(id, "10.0.0.2")) {
				String text = "전달 확인 " + UUID.randomUUID();
				from.comment(id, from.signup(), text);
				if (!stream.closedWithin(1_000) && stream.received().contains(text)) {
					return;
				}
			}
		}
		throw new AssertionError("Redis가 돌아왔는데 다른 서버로 전달되지 않음");
	}
}
