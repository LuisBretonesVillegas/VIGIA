package dev.luisbretones.vigia.api;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.luisbretones.vigia.job.SaveResult;
import dev.luisbretones.vigia.support.ApiClient;
import dev.luisbretones.vigia.support.TestCertificate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Un guardado lento, con los tiempos de producción. En otra JVM: el JDK lee sus
 * límites una sola vez.
 */
class CheckinServerSlowSaveTest {

	private static final String TOKEN = "a1".repeat(32);

	@TempDir
	Path tempDir;

	/** Lo que corre en la otra JVM. Se para al recibir algo por la entrada. */
	public static final class Main {

		public static void main(String[] args) throws IOException {
			Map<String, String> properties = Map.of("vigia.api.address", "127.0.0.1", "vigia.api.port", args[0],
					"vigia.api.cert", args[1], "vigia.api.key", args[2]);
			CheckinServer server = new CheckinServer(ApiSettings.from(properties::get).orElseThrow(),
					Map.of("dump", new TokenHash(ApiClient.sha256(TOKEN))), (job, run, outcome, finished) -> {
						System.out.println("GUARDANDO");
						try {
							// una base lenta: hace falta tiempo real, el límite es del JDK
							TimeUnit.SECONDS.sleep(12);
						} catch (InterruptedException e) {
							throw new IllegalStateException("cortado");
						}
						System.out.println("GUARDADO");
						return SaveResult.NEW;
					}, Clock.systemUTC());
			server.open();
			System.out.println("LISTO");
			System.in.read();
			server.stop();
			System.out.println("PARADO");
			System.exit(0);
		}
	}

	private String output() throws IOException {
		return Files.readString(tempDir.resolve("salida"));
	}

	@Test
	void pararEsperaUnGuardadoDe12SegundosYEseRecibeSu204() throws Exception {
		TestCertificate certificate = TestCertificate.shared();
		int port = ApiClient.freePort();
		ApiClient client = new ApiClient(port, certificate.trusting());
		Process process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-cp",
				System.getProperty("java.class.path"), Main.class.getName(), Integer.toString(port),
				certificate.writeCert(tempDir).toString(), certificate.writeKey(tempDir).toString())
				.redirectErrorStream(true).redirectOutput(tempDir.resolve("salida").toFile()).start();
		ExecutorService threads = Executors.newSingleThreadExecutor();
		try {
			await().atMost(Duration.ofSeconds(30)).until(() -> output().contains("LISTO"));
			Future<Integer> answer = threads.submit(() -> client.post("/api/v1/checkins/dump", TOKEN,
					ApiClient.body(UUID.randomUUID(), Instant.now())));
			await().atMost(Duration.ofSeconds(10)).until(() -> output().contains("GUARDANDO"));

			process.getOutputStream().write('\n');
			process.getOutputStream().flush();

			assertThat(answer.get(30, TimeUnit.SECONDS)).isEqualTo(204);
			assertThat(process.waitFor(10, TimeUnit.SECONDS)).isTrue();
			assertThat(output()).containsSubsequence("GUARDADO", "PARADO");
		} finally {
			threads.shutdownNow();
			process.destroyForcibly();
		}
	}
}
