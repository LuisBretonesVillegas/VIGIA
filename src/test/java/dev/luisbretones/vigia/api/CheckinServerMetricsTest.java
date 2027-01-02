package dev.luisbretones.vigia.api;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import dev.luisbretones.vigia.job.SaveResult;
import dev.luisbretones.vigia.support.ApiClient;
import dev.luisbretones.vigia.support.TestCertificate;

import static dev.luisbretones.vigia.support.ApiClient.bearer;
import static dev.luisbretones.vigia.support.ApiClient.body;
import static dev.luisbretones.vigia.support.ApiClient.request;
import static dev.luisbretones.vigia.support.ApiClient.sha256;
import static dev.luisbretones.vigia.support.ApiClient.status;
import static org.assertj.core.api.Assertions.assertThat;

/** {@code GET /metrics} por la red: solo con su token y sin frenar la API. */
@Timeout(60)
@ExtendWith(OutputCaptureExtension.class)
class CheckinServerMetricsTest {

	private static final String JOB_TOKEN = "a1".repeat(32);
	private static final String METRICS_TOKEN = "c3".repeat(32);
	private static final String DUMP = "/api/v1/checkins/dump";
	private static final Instant NOW = Instant.parse("2027-06-10T00:20:00Z");
	private static final String BODY = body(UUID.randomUUID(), NOW);

	@TempDir
	Path tempDir;

	private final AtomicInteger received = new AtomicInteger();
	private final AtomicLong nanos = new AtomicLong();
	private CheckinServer server;
	private ApiClient client;

	private void open(Supplier<String> text) throws IOException {
		TestCertificate certificate = TestCertificate.shared();
		int port = ApiClient.freePort();
		Map<String, String> properties = Map.of("vigia.api.address", "127.0.0.1", "vigia.api.port",
				Integer.toString(port), "vigia.api.cert", certificate.writeCert(tempDir).toString(), "vigia.api.key",
				certificate.writeKey(tempDir).toString());
		MetricsEndpoint metrics = text == null ? null : new MetricsEndpoint(new TokenHash(sha256(METRICS_TOKEN)), text);
		server = new CheckinServer(ApiSettings.from(properties::get).orElseThrow(),
				Map.of("dump", new TokenHash(sha256(JOB_TOKEN)), "metrics", new TokenHash(sha256("d4".repeat(32)))),
				(job, run, outcome, finished) -> {
					received.incrementAndGet();
					return SaveResult.NEW;
				}, Clock.fixed(NOW, ZoneOffset.UTC), nanos::get, metrics);
		server.open();
		client = new ApiClient(port, certificate.trusting());
	}

	@AfterEach
	void cerrar() {
		server.stop();
	}

	private String get(String headers) throws IOException {
		return client.raw(request("GET", "/metrics", headers, ""));
	}

	private static void isEmpty401(String response) {
		assertThat(status(response)).isEqualTo(401);
		assertThat(response).endsWith("\r\n\r\n").doesNotContain("vigia_");
	}

	@Test
	void conSuTokenDaElTextoConElTipoQuePidePrometheus() throws IOException {
		open(() -> "vigia_check_state{vigia_check=\"año\"} 1\n");

		String response = get(bearer(METRICS_TOKEN));

		assertThat(status(response)).isEqualTo(200);
		assertThat(response).containsIgnoringCase("\r\nContent-Type: text/plain; version=0.0.4\r\n")
				.containsIgnoringCase("\r\nConnection: close\r\n");
		String text = response.substring(response.indexOf("\r\n\r\n") + 4);
		assertThat(new String(text.getBytes(StandardCharsets.ISO_8859_1), StandardCharsets.UTF_8))
				.isEqualTo("vigia_check_state{vigia_check=\"año\"} 1\n");
	}

	@Test
	void sinConfigurarNoExiste() throws IOException {
		open(null);

		assertThat(status(get(bearer(METRICS_TOKEN)))).isEqualTo(404);
		assertThat(status(get(bearer(JOB_TOKEN)))).isEqualTo(404);
	}

	@Test
	void sinTokenOConOtroDaSiempreElMismo401(CapturedOutput output) throws IOException {
		open(() -> "vigia_secreto 1\n");

		isEmpty401(get(""));
		isEmpty401(get(bearer(JOB_TOKEN)));
		isEmpty401(get(bearer("d4".repeat(32))));
		isEmpty401(get(bearer(METRICS_TOKEN.toUpperCase())));
		isEmpty401(get(bearer(METRICS_TOKEN) + bearer(METRICS_TOKEN)));
		isEmpty401(get(bearer(sha256(METRICS_TOKEN))));
		assertThat(output.getAll()).contains("sin un token válido").doesNotContain(JOB_TOKEN)
				.doesNotContain(METRICS_TOKEN).doesNotContain(sha256(METRICS_TOKEN));
	}

	@ParameterizedTest
	@ValueSource(strings = {DUMP, DUMP + "/fail", DUMP + "/start", "/api/v1/checkins/metrics"})
	void elTokenDeLasMetricasNoAvisaPorNingunTrabajo(String path) throws IOException {
		open(() -> "");

		assertThat(client.post(path, METRICS_TOKEN, BODY)).isEqualTo(401);
		assertThat(received).hasValue(0);
	}

	@Test
	void otroMetodoDa405YOtraRuta404() throws IOException {
		open(() -> "");

		String post = client.raw(request("POST", "/metrics", bearer(METRICS_TOKEN), ""));
		assertThat(status(post)).isEqualTo(405);
		assertThat(post).containsIgnoringCase("\r\nAllow: GET\r\n");
		for (String path : new String[]{"/metrics/", "/metrics?x=1", "/Metrics", "/api/v1/metrics"}) {
			assertThat(status(client.raw(request("GET", path, bearer(METRICS_TOKEN), "")))).as(path).isEqualTo(404);
		}
	}

	@Test
	void compartenElLimitePorIp() throws IOException {
		open(() -> "");
		for (int i = 0; i < 30; i++) {
			assertThat(status(get(bearer(METRICS_TOKEN)))).isEqualTo(200);
		}

		String response = get(bearer(METRICS_TOKEN));
		assertThat(status(response)).isEqualTo(429);
		assertThat(response).containsIgnoringCase("Retry-After");
		nanos.addAndGet(Duration.ofMinutes(1).toNanos());
		assertThat(status(get(bearer(METRICS_TOKEN)))).isEqualTo(200);
	}

	@Test
	void siFallanDaUn503SinDetallesYLosAvisosEntran(CapturedOutput output) throws IOException {
		open(() -> {
			throw new IllegalStateException("clave-secreta");
		});

		String response = get(bearer(METRICS_TOKEN));

		assertThat(status(response)).isEqualTo(503);
		assertThat(response).endsWith("\r\n\r\n");
		assertThat(client.post(DUMP, JOB_TOKEN, BODY)).isEqualTo(204);
		assertThat(output.getAll()).doesNotContain("clave-secreta");
	}

	@Test
	void colgadasNoOcupanMasQueUnHiloYLosAvisosEntran() throws Exception {
		CountDownLatch entered = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		open(() -> {
			entered.countDown();
			try {
				release.await();
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
			return "ok 1\n";
		});
		CompletableFuture<String> hung = CompletableFuture.supplyAsync(() -> {
			try {
				return get(bearer(METRICS_TOKEN));
			} catch (IOException e) {
				return "";
			}
		});
		assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
		try {
			for (int i = 0; i < 6; i++) {
				assertThat(status(get(bearer(METRICS_TOKEN)))).isEqualTo(503);
			}
			assertThat(client.post(DUMP, JOB_TOKEN, BODY)).isEqualTo(204);
		} finally {
			release.countDown();
		}
		assertThat(status(hung.get())).isEqualTo(200);
		assertThat(status(get(bearer(METRICS_TOKEN)))).isEqualTo(200);
	}
}
