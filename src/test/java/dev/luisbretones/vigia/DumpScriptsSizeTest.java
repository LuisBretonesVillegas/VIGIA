package dev.luisbretones.vigia;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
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

import dev.luisbretones.vigia.api.ApiSettings;
import dev.luisbretones.vigia.api.CheckinReceiver;
import dev.luisbretones.vigia.api.CheckinServer;
import dev.luisbretones.vigia.api.TokenHash;
import dev.luisbretones.vigia.job.RunOutcome;
import dev.luisbretones.vigia.job.SaveResult;
import dev.luisbretones.vigia.support.ApiClient;
import dev.luisbretones.vigia.support.DumpHost;
import dev.luisbretones.vigia.support.DumpHost.Result;
import dev.luisbretones.vigia.support.TestCertificate;

import static org.assertj.core.api.Assertions.assertThat;

/** El tamaño que envían los volcados, contra la API de verdad. */
class DumpScriptsSizeTest {

	private static final String ID = "dump-documentos";
	private static final String TOKEN = "a1".repeat(32);

	@TempDir
	Path tempDir;

	private final List<String> received = new CopyOnWriteArrayList<>();
	private CheckinServer server;
	private DumpHost host;

	@BeforeEach
	void abrir() throws IOException {
		TestCertificate certificate = TestCertificate.shared();
		int port = ApiClient.freePort();
		Map<String, String> properties = Map.of("vigia.api.address", "127.0.0.1", "vigia.api.port",
				Integer.toString(port), "vigia.api.cert", certificate.writeCert(tempDir).toString(), "vigia.api.key",
				certificate.writeKey(tempDir).toString());
		host = new DumpHost(tempDir, ID, port, TOKEN, certificate.certPem());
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
		};
		server = new CheckinServer(ApiSettings.from(properties::get).orElseThrow(),
				Map.of(ID, new TokenHash(ApiClient.sha256(TOKEN))), receiver, Clock.systemUTC());
		server.open();
	}

	@AfterEach
	void cerrar() {
		server.stop();
	}

	// una variable con ese nombre en el entorno no puede pasar por el tamaño
	@ParameterizedTest
	@ValueSource(strings = {"postgres", "mariadb"})
	void unVolcadoBuenoDiceLoQueOcupaElArchivoFinal(String kind) throws IOException {
		host.variable("bytes", "7");

		Result result = host.dump(kind, ID);

		assertThat(result.exit()).as(result.output()).isZero();
		assertThat(received).containsExactly("SUCCESS " + Files.size(host.files().getFirst()));
	}

	@ParameterizedTest
	@ValueSource(strings = {"postgres", "mariadb"})
	void unVolcadoMaloNoDiceTamano(String kind) throws IOException {
		host.variable("bytes", "7");

		assertThat(host.mode("cortado").dump(kind, ID).exit()).isEqualTo(1);

		assertThat(received).containsExactly("FAIL null");
	}

	// ya medido: con bytes, el fallo recibiría un 400 y no llegaría
	@Test
	void siFallaElNombreDefinitivoElFalloLlegaSinTamano() throws IOException {
		host.failingMove();

		assertThat(host.dump("postgres", ID).exit()).isEqualTo(1);

		assertThat(received).containsExactly("FAIL null");
	}

	// rsync y vzdump avisan con la misma parte común y no dan ningún valor a bytes
	@Test
	void laParteComunNoHeredaUnTamanoDelEntorno() throws IOException, InterruptedException {
		ProcessBuilder builder = new ProcessBuilder("/bin/bash", "-c", ". deploy/vigia-job.sh; echo \"[${bytes-}]\"");
		builder.environment().put("bytes", "7");
		Process process = builder.start();

		assertThat(new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8)).isEqualTo("[]\n");
		assertThat(process.waitFor()).isZero();
	}
}
