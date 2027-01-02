package dev.luisbretones.vigia.api;

import java.io.IOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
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

import dev.luisbretones.vigia.job.SaveResult;
import dev.luisbretones.vigia.support.ApiClient;
import dev.luisbretones.vigia.support.TestCertificate;

import static dev.luisbretones.vigia.support.ApiClient.bearer;
import static dev.luisbretones.vigia.support.ApiClient.body;
import static dev.luisbretones.vigia.support.ApiClient.request;
import static dev.luisbretones.vigia.support.ApiClient.sha256;
import static dev.luisbretones.vigia.support.ApiClient.status;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/** El contrato de la API por la red, con TLS de verdad y sin base. */
@ExtendWith(OutputCaptureExtension.class)
class CheckinServerTest {

	private static final String TOKEN = "a1".repeat(32);
	private static final String OTHER_TOKEN = "b2".repeat(32);
	private static final String DUMP = "/api/v1/checkins/dump";
	private static final Instant NOW = Instant.parse("2027-06-10T00:20:00.5Z");
	private static final UUID RUN = UUID.fromString("11111111-2222-3333-4444-555555555555");
	private static final String BODY = body(RUN, NOW);
	private static final String SECRET = "jdbc:postgresql://db/vigia?password=clave-secreta";

	@TempDir
	Path tempDir;

	private final List<String> received = new ArrayList<>();
	private final AtomicLong nanos = new AtomicLong();
	private CheckinReceiver receiver = (job, run, outcome, finished) -> SaveResult.NEW;
	private CheckinServer server;
	private ApiClient client;

	@BeforeEach
	void abrir() throws IOException {
		TestCertificate certificate = TestCertificate.shared();
		int port = ApiClient.freePort();
		Map<String, String> properties = Map.of("vigia.api.address", "127.0.0.1", "vigia.api.port",
				Integer.toString(port), "vigia.api.cert", certificate.writeCert(tempDir).toString(), "vigia.api.key",
				certificate.writeKey(tempDir).toString());
		server = new CheckinServer(ApiSettings.from(properties::get).orElseThrow(),
				Map.of("dump", new TokenHash(sha256(TOKEN)), "otro", new TokenHash(sha256(OTHER_TOKEN))),
				(job, run, outcome, finished) -> {
					synchronized (received) {
						received.add(job + " " + run + " " + outcome + " " + finished);
					}
					return receiver.receive(job, run, outcome, finished);
				}, Clock.fixed(NOW, ZoneOffset.UTC), nanos::get);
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

	private void nextMinute() {
		nanos.addAndGet(Duration.ofMinutes(1).toNanos());
	}

	// --- lo normal ---

	@ParameterizedTest
	@CsvSource({"'',SUCCESS", "/fail,FAIL"})
	void unAvisoBuenoSeGuardaYDa204SinCuerpo(String suffix, String outcome) throws IOException {
		String response = client.raw(request("POST", DUMP + suffix, bearer(TOKEN), BODY));

		assertThat(status(response)).isEqualTo(204);
		assertThat(response).endsWith("\r\n\r\n");
		assertThat(received).containsExactly("dump " + RUN + " " + outcome + " 2027-06-10T00:20:00Z");
	}

	@ParameterizedTest
	@CsvSource({"NEW,204", "REPEATED_SAME,204", "REPEATED_DIFFERENT,409"})
	void elCodigoSaleDeLoQuePasoAlGuardar(SaveResult result, int expected) throws IOException {
		receiver = (job, run, outcome, finished) -> result;

		assertThat(client.post(DUMP, TOKEN, BODY)).isEqualTo(expected);
	}

	@Test
	void unCuerpoATrozosTambienVale() throws IOException {
		String chunked = "POST " + DUMP + " HTTP/1.1\r\nHost: v\r\n" + bearer(TOKEN)
				+ "Transfer-Encoding: chunked\r\n\r\n" + Integer.toHexString(BODY.length()) + "\r\n" + BODY
				+ "\r\n0\r\n\r\n";

		assertThat(status(client.raw(chunked))).isEqualTo(204);
	}

	// --- el 204 espera al guardado ---

	@Test
	void el204NoSaleHastaQueElDatoEstaGuardado() throws Exception {
		CountDownLatch saving = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		receiver = (job, run, outcome, finished) -> {
			saving.countDown();
			waitFor(release);
			return SaveResult.NEW;
		};
		ExecutorService threads = Executors.newSingleThreadExecutor();
		try {
			Future<Integer> answer = threads.submit(() -> client.post(DUMP, TOKEN, BODY));
			assertThat(saving.await(10, TimeUnit.SECONDS)).isTrue();

			assertThat(answer).isNotDone();
			release.countDown();
			assertThat(answer.get(10, TimeUnit.SECONDS)).isEqualTo(204);
		} finally {
			release.countDown();
			threads.shutdownNow();
		}
	}

	private static void waitFor(CountDownLatch latch) {
		try {
			latch.await();
		} catch (InterruptedException e) {
			throw new IllegalStateException("guardado interrumpido");
		}
	}

	@Test
	void siNoSePuedeGuardarDa503SinDetallesYSigueFuncionando(CapturedOutput output) throws IOException {
		receiver = (job, run, outcome, finished) -> {
			throw new IllegalStateException(SECRET, new SQLException(SECRET, "08006"));
		};
		String response = client.raw(request("POST", DUMP, bearer(TOKEN), BODY));

		assertThat(status(response)).isEqualTo(503);
		assertThat(response).endsWith("\r\n\r\n").doesNotContain("clave-secreta", "08006", "Exception");
		assertThat(output.getAll()).contains("08006", "dump").doesNotContain("clave-secreta");

		receiver = (job, run, outcome, finished) -> SaveResult.NEW;
		assertThat(client.post(DUMP, TOKEN, BODY)).isEqualTo(204);
	}

	@Test
	void niUnErrorDeJavaDejaLaPeticionSinRespuesta(CapturedOutput output) throws IOException {
		receiver = (job, run, outcome, finished) -> {
			throw new StackOverflowError(SECRET);
		};

		assertThat(client.post(DUMP, TOKEN, BODY)).isEqualTo(503);
		assertThat(output.getAll()).contains("StackOverflowError").doesNotContain("clave-secreta");
	}

	@Test
	void soloHayUnGuardadoALaVezYElQueEsperaDemasiadoRecibe503() throws Exception {
		CountDownLatch saving = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		AtomicInteger together = new AtomicInteger();
		AtomicInteger most = new AtomicInteger();
		receiver = (job, run, outcome, finished) -> {
			most.accumulateAndGet(together.incrementAndGet(), Math::max);
			saving.countDown();
			waitFor(release);
			together.decrementAndGet();
			return SaveResult.NEW;
		};
		ExecutorService threads = Executors.newCachedThreadPool();
		try {
			Future<Integer> first = threads.submit(() -> client.post(DUMP, TOKEN, BODY));
			assertThat(saving.await(10, TimeUnit.SECONDS)).isTrue();

			assertThat(client.post("/api/v1/checkins/otro", OTHER_TOKEN, BODY)).isEqualTo(503);
			release.countDown();

			assertThat(first.get(10, TimeUnit.SECONDS)).isEqualTo(204);
			assertThat(most).hasValue(1);
			assertThat(received).hasSize(1);
		} finally {
			release.countDown();
			threads.shutdownNow();
		}
	}

	// --- 401 ---

	@Test
	void losCuatroCasosDe401SonIdenticos() throws IOException {
		String expected = withoutDate(client.raw(request("POST", DUMP, bearer("c3".repeat(32)), BODY)));
		assertThat(status(expected)).isEqualTo(401);
		assertThat(expected).endsWith("\r\n\r\n");

		List<String> others = List.of(
				// trabajo inexistente, token de otro trabajo y cabecera ausente
				request("POST", "/api/v1/checkins/no-existe", bearer(TOKEN), BODY),
				request("POST", DUMP, bearer(OTHER_TOKEN), BODY), request("POST", DUMP, "", BODY),
				// y las demás formas de no traer el token
				request("POST", "/api/v1/checkins/DUMP", bearer(TOKEN), BODY),
				request("POST", "/api/v1/checkins/%64ump", bearer(TOKEN), BODY),
				request("POST", "/api/v1/checkins/no-existe/fail", bearer(TOKEN), BODY),
				request("POST", "/api/v1/checkins/no-existe", "", BODY),
				request("POST", "/api/v1/checkins/no-existe", bearer("mal"), BODY),
				request("POST", DUMP, bearer(""), BODY), request("POST", DUMP, bearer(TOKEN.toUpperCase()), BODY),
				request("POST", DUMP, bearer(TOKEN + "0"), BODY), request("POST", DUMP, bearer(sha256(TOKEN)), BODY),
				request("POST", DUMP, "Authorization: Basic " + TOKEN + "\r\n", BODY),
				request("POST", DUMP, "Authorization: " + TOKEN + "\r\n", BODY),
				request("POST", DUMP, bearer(TOKEN) + bearer(TOKEN), BODY),
				// un cuerpo que no vale no se mira antes que el token
				request("POST", DUMP, bearer(OTHER_TOKEN), "x"),
				request("POST", "/api/v1/checkins/no-existe", bearer(TOKEN), "x".repeat(5000)));
		for (String request : others) {
			assertThat(withoutDate(client.raw(request))).as(request).isEqualTo(expected);
		}
		assertThat(received).isEmpty();
	}

	@Test
	void los401DejanUnaLineaPorMinutoConCuantosHanSido(CapturedOutput output) throws IOException {
		for (int i = 0; i < 5; i++) {
			client.post(DUMP, OTHER_TOKEN, BODY);
		}
		assertThat(output.getAll().lines().filter(l -> l.contains("sin un token"))).singleElement().asString()
				.contains("WARN", " 1 ");

		nextMinute();
		client.post(DUMP, TOKEN, BODY);

		assertThat(output.getAll().lines().filter(l -> l.contains("sin un token"))).hasSize(2).last().asString()
				.contains(" 4 ");
	}

	@Test
	void nadaDeLoRecibidoLlegaAlLog(CapturedOutput output) throws IOException {
		receiver = (job, run, outcome, finished) -> {
			throw new IllegalStateException(SECRET);
		};
		String marked = "cuerpo-marcado";

		client.post(DUMP, TOKEN, BODY);
		client.post(DUMP, TOKEN, marked);
		client.post("/api/v1/checkins/trabajo-marcado", TOKEN, marked);
		client.raw(request("POST", "/ruta-marcada", bearer(TOKEN), marked));
		client.raw("BASURA-marcada\r\n\r\n");

		assertThat(output.getAll()).doesNotContain(TOKEN, sha256(TOKEN), "marcad", RUN.toString(), "clave-secreta");
	}

	// --- el resto del contrato ---

	@ParameterizedTest
	@ValueSource(strings = {"/", "/api/v1/checkins", "/api/v1/checkins/", "/api/v1/checkins/dump/",
			"/api/v1/checkins/dump/start", "/api/v1/checkins/dump/fail/", "/api/v1/checkins/dump/FAIL",
			"/api/v2/checkins/dump", "/api/v1/checkins/../checkins/dump", "/api/v1/checkins/dump?x=1",
			"/api/v1/checkins//fail", "/API/v1/checkins/dump"})
	void otraRutaDa404(String path) throws IOException {
		assertThat(client.post(path, TOKEN, BODY)).isEqualTo(404);
		assertThat(received).isEmpty();
	}

	@ParameterizedTest
	@ValueSource(strings = {"GET", "HEAD", "PUT", "DELETE", "OPTIONS", "TRACE", "post"})
	void otroMetodoDa405ExistaONoElTrabajo(String method) throws IOException {
		String existing = client.raw(request(method, DUMP, bearer(TOKEN), BODY));

		assertThat(status(existing)).isEqualTo(405);
		assertThat(withoutDate(client.raw(request(method, "/api/v1/checkins/no-existe", "", BODY))))
				.isEqualTo(withoutDate(existing));
		assertThat(received).isEmpty();
	}

	@ParameterizedTest
	@CsvSource({"1024,400", "1025,413", "3000,413", "60000,413"})
	void unCuerpoDeMasDe1KbDa413(int size, int expected) throws IOException {
		assertThat(client.post(DUMP, TOKEN, "x".repeat(size))).isEqualTo(expected);
		assertThat(received).isEmpty();
	}

	// el JDK lee hasta 64 KB de más y corta: el 413 puede no llegar, pero no se
	// guarda
	@Test
	void unCuerpoEnormeNoSeGuardaYLaApiSigue() throws IOException {
		int status;
		try {
			status = client.post(DUMP, TOKEN, BODY + "x".repeat(5_000_000));
		} catch (IOException e) {
			status = 0;
		}

		assertThat(status).isIn(0, 413);
		assertThat(received).isEmpty();
		assertThat(client.post(DUMP, TOKEN, BODY)).isEqualTo(204);
	}

	@Test
	void unCuerpoATrozosTampocoPasaDe1Kb() throws IOException {
		String chunk = "400\r\n" + "x".repeat(1024) + "\r\n";
		String start = "POST " + DUMP + " HTTP/1.1\r\nHost: v\r\n" + bearer(TOKEN)
				+ "Transfer-Encoding: chunked\r\n\r\n";

		assertThat(status(client.raw(start + chunk + chunk + "0\r\n\r\n"))).isEqualTo(413);
		assertThat(status(client.raw(start + "zz\r\nmal\r\n0\r\n\r\n"))).isEqualTo(400);
	}

	// el reloj de la petición no lleva fracciones y el de Vigía va en el medio
	// segundo
	@ParameterizedTest
	@CsvSource({"-899,204", "-900,422", "-86400,422", "0,204", "300,204", "301,422", "86400,422"})
	void laHoraDeFinTieneMargen(long seconds, int expected) throws IOException {
		assertThat(client.post(DUMP, TOKEN, body(RUN, NOW.plusSeconds(seconds)))).isEqualTo(expected);
		assertThat(received).hasSize(expected == 204 ? 1 : 0);
	}

	// --- límites ---

	@Test
	void cadaTrabajoTiene10PorMinutoContandoLasRepeticiones() throws IOException {
		for (int i = 0; i < 10; i++) {
			assertThat(client.post(DUMP, TOKEN, BODY)).isEqualTo(204);
		}
		String response = client.raw(request("POST", DUMP, bearer(TOKEN), BODY));

		assertThat(status(response)).isEqualTo(429);
		assertThat(response).containsPattern("(?i)retry-after: [0-9]{1,2}\r\n");
		assertThat(client.post("/api/v1/checkins/otro", OTHER_TOKEN, BODY)).as("otro trabajo").isEqualTo(204);
		// un token malo no gasta el límite del trabajo ni dice que existe
		assertThat(client.post(DUMP, OTHER_TOKEN, BODY)).isEqualTo(401);
		nextMinute();
		assertThat(client.post(DUMP, TOKEN, BODY)).isEqualTo(204);
	}

	@Test
	void unTokenMaloNoGastaElLimiteDelTrabajo() throws IOException {
		for (int i = 0; i < 15; i++) {
			client.post(DUMP, OTHER_TOKEN, BODY);
		}

		assertThat(client.post(DUMP, TOKEN, BODY)).isEqualTo(204);
	}

	@Test
	void cadaIpTiene30PorMinutoAntesDeMirarElToken() throws IOException {
		for (int i = 0; i < 30; i++) {
			assertThat(client.post("/otra", TOKEN, BODY)).isEqualTo(404);
		}

		assertThat(client.post(DUMP, TOKEN, BODY)).isEqualTo(429);
		assertThat(client.post(DUMP, OTHER_TOKEN, BODY)).isEqualTo(429);
		assertThat(received).isEmpty();
		nextMinute();
		assertThat(client.post(DUMP, TOKEN, BODY)).isEqualTo(204);
	}

	// --- TLS, abrir y parar ---

	@Test
	void sinTlsNoResponde() throws IOException {
		try (Socket plain = client.connectPlain()) {
			plain.getOutputStream()
					.write(request("POST", DUMP, bearer(TOKEN), BODY).getBytes(StandardCharsets.US_ASCII));

			assertThat(new String(plain.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1))
					.doesNotContain("HTTP/1.1");
		}
		assertThat(received).isEmpty();
	}

	@Test
	void pararDejaTerminarElGuardadoAMediasConSuRespuestaYNoEmpiezaOtro() throws Exception {
		CountDownLatch saving = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		receiver = (job, run, outcome, finished) -> {
			saving.countDown();
			waitFor(release);
			return SaveResult.NEW;
		};
		ExecutorService threads = Executors.newCachedThreadPool();
		try {
			Future<Integer> first = threads.submit(() -> client.post(DUMP, TOKEN, BODY));
			assertThat(saving.await(10, TimeUnit.SECONDS)).isTrue();
			Future<Integer> waiting = threads.submit(() -> client.post("/api/v1/checkins/otro", OTHER_TOKEN, BODY));
			// la segunda ya está dentro, esperando su turno
			await().atMost(Duration.ofSeconds(4))
					.until(() -> Thread.getAllStackTraces().entrySet().stream()
							.anyMatch(e -> e.getKey().getName().equals("api")
									&& e.getKey().getState() == Thread.State.TIMED_WAITING
									&& List.of(e.getValue()).toString().contains("CheckinHandler.save")));
			Future<?> stop = threads.submit(server::stop);
			await().atMost(Duration.ofSeconds(4)).until(() -> Thread.getAllStackTraces().values().stream()
					.anyMatch(stack -> List.of(stack).toString().contains("CheckinServer.stop")));
			assertThat(stop).isNotDone();

			release.countDown();

			assertThat(first.get(10, TimeUnit.SECONDS)).isEqualTo(204);
			assertThat(waiting.get(10, TimeUnit.SECONDS)).isEqualTo(503);
			stop.get(10, TimeUnit.SECONDS);
			assertThat(received).hasSize(1);
			assertThatThrownBy(() -> client.post(DUMP, TOKEN, BODY)).isInstanceOf(IOException.class);
		} finally {
			release.countDown();
			threads.shutdownNow();
		}
	}

	@Test
	void pararSinPeticionesEsInmediatoYNoSeVuelveAAbrir() throws IOException {
		long start = System.nanoTime();
		server.stop();
		server.stop();

		assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(3));
		server.open();
		assertThatThrownBy(() -> client.post(DUMP, TOKEN, BODY)).isInstanceOf(IOException.class);
	}

	@Test
	void abrirDosVecesNoHaceNada() throws IOException {
		server.open();

		assertThat(client.post(DUMP, TOKEN, BODY)).isEqualTo(204);
	}
}
