package com.gy.live.support;

import com.gy.live.LivePlatformApplication;
import com.jayway.jsonpath.JsonPath;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.context.TypeExcludeFilter;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.type.classreading.MetadataReader;
import org.springframework.core.type.classreading.MetadataReaderFactory;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** 실제 포트로 띄운 앱 하나. 두 개를 같은 DB, Redis에 붙여 여러 서버 배포를 흉내 낸다. */
public final class LiveServer implements AutoCloseable {

	private final HttpClient http = HttpClient.newHttpClient();
	private final ConfigurableApplicationContext context;
	private final String base;

	private LiveServer(ConfigurableApplicationContext context) {
		this.context = context;
		this.base = "http://localhost:" + context.getEnvironment().getProperty("local.server.port");
	}

	public static LiveServer start(PostgreSQLContainer postgres, String redisUrl) {
		return new LiveServer(new SpringApplicationBuilder(LivePlatformApplication.class, FakeLiveKitConfig.class)
				// 직접 띄운 앱은 테스트용 설정(TestcontainersConfig 등)까지 스캔하므로 뺀다
				.initializers(ctx -> ctx.getBeanFactory()
						.registerSingleton("excludeTestConfiguration", new ExcludeTestConfiguration()))
				.run("--server.port=0",
						"--spring.datasource.url=" + postgres.getJdbcUrl(),
						"--spring.datasource.username=" + postgres.getUsername(),
						"--spring.datasource.password=" + postgres.getPassword(),
						"--spring.datasource.hikari.maximum-pool-size=10",
						"--app.redis.url=" + redisUrl,
						"--app.limit.trusted-proxies=1",
						"--app.limit.streams-per-ip=3",
						"--app.livekit.url=wss://test.livekit.cloud",
						"--app.livekit.api-key=" + IntegrationTest.LIVEKIT_KEY,
						"--app.livekit.api-secret=" + IntegrationTest.LIVEKIT_SECRET,
						"--app.livekit.broadcaster-grace=200ms",
						"--app.livekit.reconcile-interval=1h",
						"--app.toss.reconcile-interval=1h",
						"--app.recording.reconcile-interval=1h"));
	}

	public <T> T bean(Class<T> type) {
		return context.getBean(type);
	}

	/** 새 사용자를 가입시키고 토큰을 준다. */
	public String signup(String email) throws Exception {
		return send("POST", "/api/auth/signup", null, null,
				"{\"email\":\"%s\",\"password\":\"password123\",\"nickname\":\"사용자\"}".formatted(email))
				.headers().firstValue("Set-Cookie").orElseThrow().replaceAll("^access_token=([^;]+).*", "$1");
	}

	public String signup() throws Exception {
		return signup(UUID.randomUUID() + "@example.com");
	}

	public long startBroadcast(String token) throws Exception {
		long id = idOf(send("POST", "/api/broadcasts", token, null, "{\"title\":\"방송\"}"));
		send("POST", "/api/broadcasts/" + id + "/start", token, null, "");
		return id;
	}

	public HttpResponse<String> login(String email, String password, String ip) throws Exception {
		return send("POST", "/api/auth/login", null, ip,
				"{\"email\":\"%s\",\"password\":\"%s\"}".formatted(email, password));
	}

	public HttpResponse<String> comment(long broadcastId, String token, String content) throws Exception {
		return send("POST", "/api/broadcasts/" + broadcastId + "/comments", token, null,
				"{\"content\":\"%s\"}".formatted(content));
	}

	public HttpResponse<String> send(String method, String path, String token, String ip, String body)
			throws IOException, InterruptedException {
		HttpRequest.Builder request = request(path, ip).header("Content-Type", "application/json")
				.method(method, HttpRequest.BodyPublishers.ofString(body));
		if (token != null) {
			request.header("Authorization", "Bearer " + token);
		}
		return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
	}

	public static long idOf(HttpResponse<String> response) {
		return ((Number) JsonPath.read(response.body(), "$.id")).longValue();
	}

	/** 댓글 스트림에 붙는다. 첫 줄(:connected)까지 받은 뒤 돌아온다. */
	public Stream subscribe(long broadcastId, String ip) throws Exception {
		HttpResponse<java.io.InputStream> response = http.send(
				request("/api/broadcasts/" + broadcastId + "/comments/stream", ip)
						.header("Accept", "text/event-stream").build(),
				HttpResponse.BodyHandlers.ofInputStream());
		return new Stream(response);
	}

	private HttpRequest.Builder request(String path, String ip) {
		HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(base + path));
		return ip == null ? request : request.header("X-Forwarded-For", ip);
	}

	@Override
	public void close() {
		context.close();
		http.shutdownNow();
	}

	/** 시청자 한 명의 SSE 연결. */
	public static final class Stream implements AutoCloseable {

		private final HttpResponse<java.io.InputStream> response;
		private final StringBuffer received = new StringBuffer();
		private final Thread reader;

		private Stream(HttpResponse<java.io.InputStream> response) throws Exception {
			this.response = response;
			this.reader = Thread.ofVirtual().start(() -> {
				try (var lines = new BufferedReader(
						new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
					for (String line; (line = lines.readLine()) != null; ) {
						received.append(line).append('\n');
					}
				} catch (IOException e) {
					// 서버나 테스트가 연결을 끊었다
				}
			});
			if (response.statusCode() == 200) {
				await(":connected");
			}
		}

		public int status() {
			return response.statusCode();
		}

		public String received() {
			return received.toString();
		}

		/** text가 올 때까지 최대 5초 기다린다. */
		public void await(String text) throws InterruptedException {
			long deadline = System.nanoTime() + 5_000_000_000L;
			while (received.indexOf(text) < 0) {
				if (System.nanoTime() > deadline) {
					throw new AssertionError("5초 안에 받지 못함: " + text + "\n받은 것:\n" + received);
				}
				Thread.sleep(10);
			}
		}

		/** 서버가 연결을 닫을 때까지 기다린다. */
		public boolean closedWithin(long millis) throws InterruptedException {
			return reader.join(java.time.Duration.ofMillis(millis));
		}

		@Override
		public void close() throws IOException {
			response.body().close();
		}
	}

	private static final class ExcludeTestConfiguration extends TypeExcludeFilter {

		@Override
		public boolean match(MetadataReader reader, MetadataReaderFactory factory) {
			return reader.getAnnotationMetadata().hasAnnotation(TestConfiguration.class.getName());
		}

		@Override
		public boolean equals(Object other) {
			return other instanceof ExcludeTestConfiguration;
		}

		@Override
		public int hashCode() {
			return getClass().hashCode();
		}
	}
}
