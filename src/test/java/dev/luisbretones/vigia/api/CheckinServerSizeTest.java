package dev.luisbretones.vigia.api;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.luisbretones.vigia.job.RunOutcome;
import dev.luisbretones.vigia.job.SaveResult;
import dev.luisbretones.vigia.support.ApiClient;
import dev.luisbretones.vigia.support.TestCertificate;

import static org.assertj.core.api.Assertions.assertThat;

/** El tamaño de la copia, que solo puede ir en un éxito. */
class CheckinServerSizeTest {

	private static final String TOKEN = "a1".repeat(32);
	private static final String DUMP = "/api/v1/checkins/dump";
	private static final Instant NOW = Instant.parse("2027-06-10T00:20:00Z");
	private static final UUID RUN = UUID.fromString("11111111-2222-3333-4444-555555555555");
	private static final String BODY = ApiClient.body(RUN, NOW);

	@TempDir
	Path tempDir;

	private final List<String> received = new CopyOnWriteArrayList<>();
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
				throw new AssertionError("se pierde el tamaño");
			}

			@Override
			public SaveResult receive(String jobId, UUID runId, RunOutcome outcome, Instant finishedAt, Long bytes) {
				received.add(outcome + " " + bytes);
				return SaveResult.NEW;
			}

			@Override
			public void start(String jobId, UUID runId) {
				received.add("START");
			}
		};
		server = new CheckinServer(ApiSettings.from(properties::get).orElseThrow(),
				Map.of("dump", new TokenHash(ApiClient.sha256(TOKEN))), receiver, Clock.fixed(NOW, ZoneOffset.UTC));
		server.open();
		client = new ApiClient(port, certificate.trusting());
	}

	@AfterEach
	void cerrar() {
		server.stop();
	}

	// los scripts de la 2.1 y la 2.2 no lo envían
	@Test
	void unExitoValeConYSinTamano() throws IOException {
		assertThat(client.post(DUMP, TOKEN, BODY)).isEqualTo(204);
		assertThat(client.post(DUMP, TOKEN, BODY + "&bytes=123456789012")).isEqualTo(204);
		assertThat(client.post(DUMP, TOKEN, BODY + "&bytes=0")).isEqualTo(204);

		assertThat(received).containsExactly("SUCCESS null", "SUCCESS 123456789012", "SUCCESS 0");
	}

	@ParameterizedTest
	@ValueSource(strings = {"&bytes=", "&bytes=-1", "&bytes=+1", "&bytes=1.5", "&bytes=1e9", "&bytes=0x10", "&bytes= 1",
			"&bytes=1 ", "&bytes=1\n", "&bytes=1&", "&bytes=1&bytes=2", "&bytes=1&x=1", "&BYTES=1",
			"&bytes=1000000000000000", "&bytes=99999999999999999999", "&bytes=1'; DROP TABLE job_run", "&size=1",
			"&bytes=%31", "&&bytes=1"})
	void unTamanoMalEscritoDa400YNoSeGuarda(String size) throws IOException {
		assertThat(client.post(DUMP, TOKEN, BODY + size)).isEqualTo(400);
		assertThat(received).isEmpty();
	}

	@Test
	void unTamanoConCifrasDeOtroAlfabetoNoVale() {
		assertThat(CheckinBody.parse((BODY + "&bytes=١").getBytes(StandardCharsets.UTF_8))).isNull();
	}

	@Test
	void unFalloOUnInicioConTamanoDa400() throws IOException {
		assertThat(client.post(DUMP + "/fail", TOKEN, BODY + "&bytes=1")).isEqualTo(400);
		assertThat(client.post(DUMP + "/start", TOKEN, "run_id=" + RUN + "&bytes=1")).isEqualTo(400);
		assertThat(received).isEmpty();

		assertThat(client.post(DUMP + "/fail", TOKEN, BODY)).isEqualTo(204);
		assertThat(received).containsExactly("FAIL null");
	}
}
