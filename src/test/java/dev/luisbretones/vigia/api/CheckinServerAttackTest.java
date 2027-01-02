package dev.luisbretones.vigia.api;

import java.io.IOException;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.SSLSocket;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.luisbretones.vigia.job.SaveResult;
import dev.luisbretones.vigia.support.ApiClient;
import dev.luisbretones.vigia.support.TestCertificate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Clientes que se quedan a medias. El servidor va en otra JVM: el JDK lee sus
 * límites una sola vez, y en esta otro test pudo usar antes su servidor.
 */
class CheckinServerAttackTest {

	private static final String TOKEN = "a1".repeat(32);

	@TempDir
	Path tempDir;

	private Process process;
	private ApiClient client;

	/** Lo que corre en la otra JVM. */
	public static final class Main {

		public static void main(String[] args) throws IOException {
			Map<String, String> properties = Map.of("vigia.api.address", "127.0.0.1", "vigia.api.port", args[0],
					"vigia.api.cert", args[1], "vigia.api.key", args[2]);
			new CheckinServer(ApiSettings.from(properties::get).orElseThrow(),
					Map.of("dump", new TokenHash(ApiClient.sha256(TOKEN))),
					(job, run, outcome, finished) -> SaveResult.NEW, Clock.systemUTC()).open();
			// sigue hasta que el test lo mata o muere
			while (System.in.read() != -1) {
				continue;
			}
		}
	}

	@BeforeEach
	void arrancar() throws IOException {
		TestCertificate certificate = TestCertificate.shared();
		int port = ApiClient.freePort();
		process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-cp",
				System.getProperty("java.class.path"), Main.class.getName(), Integer.toString(port),
				certificate.writeCert(tempDir).toString(), certificate.writeKey(tempDir).toString())
				.redirectErrorStream(true).redirectOutput(tempDir.resolve("salida").toFile()).start();
		client = new ApiClient(port, certificate.trusting());
		await().atMost(Duration.ofSeconds(30)).ignoreExceptions().until(() -> post() == 204);
	}

	@AfterEach
	void matar() {
		process.destroyForcibly();
	}

	private int post() throws IOException {
		return client.post("/api/v1/checkins/dump", TOKEN, ApiClient.body(UUID.randomUUID(), Instant.now()));
	}

	/** Segundos hasta que el servidor corta. */
	private long secondsUntilCut(String partial, boolean tls) throws IOException {
		long start = System.nanoTime();
		try (Socket socket = tls ? client.connect() : client.connectPlain()) {
			socket.getOutputStream().write(partial.getBytes(StandardCharsets.US_ASCII));
			socket.getOutputStream().flush();
			try {
				socket.getInputStream().readAllBytes();
			} catch (SocketTimeoutException e) {
				throw new AssertionError("no lo ha cortado");
			} catch (IOException e) {
				return Duration.ofNanos(System.nanoTime() - start).toSeconds();
			}
		}
		return Duration.ofNanos(System.nanoTime() - start).toSeconds();
	}

	@Test
	void cortaALosQueSeQuedanAMedias() throws Exception {
		String start = "POST /api/v1/checkins/dump HTTP/1.1\r\n" + ApiClient.bearer(TOKEN);
		ExecutorService threads = Executors.newCachedThreadPool();
		try {
			List<Future<Long>> cuts = new ArrayList<>();
			cuts.add(threads.submit(() -> secondsUntilCut(start, true)));
			cuts.add(threads.submit(() -> secondsUntilCut(start + "Content-Length: 90\r\n\r\nrun_id=", true)));
			cuts.add(threads.submit(() -> secondsUntilCut("", true)));
			cuts.add(threads.submit(() -> secondsUntilCut("\u0016\u0003\u0001", false)));
			cuts.add(threads.submit(() -> secondsUntilCut("", false)));

			for (Future<Long> cut : cuts) {
				assertThat(cut.get(30, TimeUnit.SECONDS)).isLessThanOrEqualTo(20);
			}
		} finally {
			threads.shutdownNow();
		}
		assertThat(post()).isEqualTo(204);
	}

	@Test
	void unaCabeceraEnormeSeCorta() throws IOException {
		String request = "POST / HTTP/1.1\r\nX: " + "x".repeat(20_000) + "\r\n\r\n";
		String response;
		try {
			response = client.raw(request);
		} catch (IOException e) {
			response = "";
		}

		assertThat(ApiClient.status(response)).as("404 si la hubiera leído entera").isNotEqualTo(404);
		assertThat(post()).isEqualTo(204);
	}

	@Test
	void conMuchasConexionesAMediasSigueVivaYVuelveAResponder() throws Exception {
		List<SSLSocket> open = new ArrayList<>();
		ExecutorService threads = Executors.newCachedThreadPool();
		try {
			for (int i = 0; i < 100; i++) {
				threads.submit(() -> {
					SSLSocket socket = client.connect();
					synchronized (open) {
						open.add(socket);
					}
					socket.getOutputStream().write("POST ".getBytes(StandardCharsets.US_ASCII));
					return null;
				});
			}

			await().atMost(Duration.ofSeconds(60)).pollDelay(Duration.ofSeconds(2)).ignoreExceptions()
					.until(() -> post() == 204);
			assertThat(process.isAlive()).isTrue();
		} finally {
			threads.shutdownNow();
			synchronized (open) {
				for (SSLSocket socket : open) {
					socket.close();
				}
			}
		}
	}

	@Test
	void noAceptaMasDe32ConexionesALaVez() throws Exception {
		List<Socket> open = new ArrayList<>();
		int cut = 0;
		try {
			for (int i = 0; i < 40; i++) {
				open.add(client.connectPlain());
			}
			for (Socket socket : open) {
				cut += isCut(socket) ? 1 : 0;
			}
		} finally {
			for (Socket socket : open) {
				socket.close();
			}
		}
		// 9 si la conexión con la que se esperó al arranque aún no se había cerrado
		assertThat(cut).isBetween(8, 9);
	}

	private static boolean isCut(Socket socket) throws IOException {
		socket.setSoTimeout(50);
		try {
			return socket.getInputStream().read() == -1;
		} catch (SocketTimeoutException e) {
			return false;
		} catch (SocketException e) {
			return true;
		}
	}
}
