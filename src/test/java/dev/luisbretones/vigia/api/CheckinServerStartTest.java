package dev.luisbretones.vigia.api;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import dev.luisbretones.vigia.job.RunOutcome;
import dev.luisbretones.vigia.job.SaveResult;
import dev.luisbretones.vigia.support.ApiClient;
import dev.luisbretones.vigia.support.TestCertificate;

import static dev.luisbretones.vigia.support.ApiClient.bearer;
import static dev.luisbretones.vigia.support.ApiClient.request;
import static dev.luisbretones.vigia.support.ApiClient.sha256;
import static dev.luisbretones.vigia.support.ApiClient.status;
import static org.assertj.core.api.Assertions.assertThat;

/** El aviso de que un trabajo empieza, por la red y con TLS de verdad. */
@ExtendWith(OutputCaptureExtension.class)
class CheckinServerStartTest {

	private static final String TOKEN = "a1".repeat(32);
	private static final String OTHER_TOKEN = "b2".repeat(32);
	private static final String DUMP = "/api/v1/checkins/dump";
	private static final String START = DUMP + "/start";
	private static final Instant NOW = Instant.parse("2027-06-10T00:20:00Z");
	private static final String RUN_ID = "11111111-2222-3333-4444-555555555555";
	private static final UUID RUN = UUID.fromString(RUN_ID);
	private static final String BODY = "run_id=" + RUN_ID;

	@TempDir
	Path tempDir;

	private final List<String> received = new CopyOnWriteArrayList<>();
	private final AtomicLong nanos = new AtomicLong();
	private volatile boolean databaseDown;
	private CheckinServer server;
	private ApiClient client;

	@BeforeEach
	void abrir() throws IOException {
		TestCertificate certificate = TestCertificate.shared();
		int port = ApiClient.freePort();
		Map<String, String> properties = Map.of("vigia.api.address", "127.0.0.1", "vigia.api.port",
				Integer.toString(port), "vigia.api.cert", certificate.writeCert(tempDir).toString(), "vigia.api.key",
				certificate.writeKey(tempDir).toString());
		CheckinReceiver receiver = new CheckinReceiver() {
			@Override
			public SaveResult receive(String jobId, UUID runId, RunOutcome outcome, Instant finishedAt) {
				received.add(jobId + " " + runId + " " + outcome);
				return SaveResult.NEW;
			}

			@Override
			public void start(String jobId, UUID runId) {
				if (databaseDown) {
					throw new IllegalStateException("clave-secreta");
				}
				received.add(jobId + " " + runId + " START");
			}
		};
		server = new CheckinServer(ApiSettings.from(properties::get).orElseThrow(),
				Map.of("dump", new TokenHash(sha256(TOKEN)), "otro", new TokenHash(sha256(OTHER_TOKEN))), receiver,
				Clock.fixed(NOW, ZoneOffset.UTC), nanos::get);
		server.open();
		client = new ApiClient(port, certificate.trusting());
	}

	@AfterEach
	void cerrar() {
		server.stop();
	}

	private static String withoutDate(String response) {
		return response.replaceAll("(?i)date: [^\r]*\r\n", "");
	}

	@Test
	void unInicioBuenoDa204YNoCuentaComoFinal() throws IOException {
		assertThat(client.post(START, TOKEN, BODY)).isEqualTo(204);

		assertThat(received).containsExactly("dump " + RUN + " START");
	}

	// el cuerpo de un final tampoco vale: la hora de Vigía es la única que cuenta
	@ParameterizedTest
	@ValueSource(strings = {"", "run_id=", "run_id=1", BODY + "&finished_at=1812586800", BODY + "&" + BODY,
			BODY + "&x=1", " " + BODY, BODY + "\n", "started_at=1", "RUN_ID=11111111-2222-3333-4444-555555555555"})
	void otroCuerpoDa400(String body) throws IOException {
		assertThat(client.post(START, TOKEN, body)).isEqualTo(400);
		assertThat(received).isEmpty();
	}

	@ParameterizedTest
	@ValueSource(strings = {"", "/fail"})
	void elCuerpoDeUnInicioNoValeComoFinal(String suffix) throws IOException {
		assertThat(client.post(DUMP + suffix, TOKEN, BODY)).isEqualTo(400);
		assertThat(received).isEmpty();
	}

	@Test
	void sinTokenValidoDaElMismo401QueUnTrabajoQueNoExiste() throws IOException {
		String unknown = withoutDate(
				client.raw(request("POST", "/api/v1/checkins/no-existe/start", bearer(TOKEN), BODY)));

		assertThat(status(unknown)).isEqualTo(401);
		assertThat(withoutDate(client.raw(request("POST", START, bearer(OTHER_TOKEN), BODY)))).isEqualTo(unknown);
		assertThat(withoutDate(client.raw(request("POST", START, "", BODY)))).isEqualTo(unknown);
		assertThat(received).isEmpty();
	}

	@ParameterizedTest
	@CsvSource({"GET,/start,405", "POST,/start/,404", "POST,/start?x=1,404", "POST,/start/fail,404",
			"POST,/fail/start,404"})
	void otraRutaOMetodoNoVale(String method, String suffix, int expected) throws IOException {
		assertThat(status(client.raw(request(method, DUMP + suffix, bearer(TOKEN), BODY)))).isEqualTo(expected);
		assertThat(received).isEmpty();
	}

	@Test
	void masDe1KbDa413() throws IOException {
		assertThat(client.post(START, TOKEN, "x".repeat(1025))).isEqualTo(413);
	}

	@Test
	void siNoSeGuardaDa503SinDetallesYElFinalEntra(CapturedOutput output) throws IOException {
		databaseDown = true;

		assertThat(client.post(START, TOKEN, BODY)).isEqualTo(503);
		assertThat(client.post(DUMP + "/fail", TOKEN, ApiClient.body(RUN, NOW))).isEqualTo(204);

		assertThat(received).containsExactly("dump " + RUN + " FAIL");
		assertThat(output.getAll()).doesNotContain("clave-secreta", RUN.toString(), TOKEN);
	}

	// si compartieran límite, los inicios podrían dejar fuera al aviso de un fallo
	@Test
	void losIniciosTienenSuPropioLimiteYNoGastanElDeLosFinales() throws IOException {
		for (int i = 0; i < 10; i++) {
			assertThat(client.post(START, TOKEN, BODY)).isEqualTo(204);
		}
		assertThat(status(client.raw(request("POST", START, bearer(TOKEN), BODY)))).isEqualTo(429);

		for (int i = 0; i < 10; i++) {
			assertThat(client.post(DUMP + "/fail", TOKEN, ApiClient.body(RUN, NOW))).isEqualTo(204);
		}
		nanos.addAndGet(Duration.ofMinutes(1).toNanos());
		assertThat(client.post(START, TOKEN, BODY)).isEqualTo(204);
	}
}
