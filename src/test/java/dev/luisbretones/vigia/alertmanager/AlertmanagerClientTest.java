package dev.luisbretones.vigia.alertmanager;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;

import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.yaml.snakeyaml.Yaml;

import dev.luisbretones.vigia.api.ApiSettings;
import dev.luisbretones.vigia.support.TestCertificate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

/** Cada alerta va sola, cifrada o en loopback, y sus claves no salen. */
@Timeout(30)
class AlertmanagerClientTest {

	private static final String URL = "VIGIA_ALERTMANAGER_URL";
	private static final String CA = "VIGIA_ALERTMANAGER_CA";
	private static final String USER = "VIGIA_ALERTMANAGER_USER";
	private static final String PASSWORD = "VIGIA_ALERTMANAGER_PASSWORD";
	private static final String SECRET = "clave-secreta";
	private static final Instant START = Instant.parse("2027-06-10T00:20:00Z");
	private static final Instant END = Instant.parse("2027-07-10T00:20:00Z");

	@TempDir
	Path tempDir;

	private final List<String> requests = new CopyOnWriteArrayList<>();
	private final List<String> bodies = new CopyOnWriteArrayList<>();
	private final List<Map<String, List<String>>> headers = new CopyOnWriteArrayList<>();
	private final CountDownLatch release = new CountDownLatch(1);
	private final Map<String, String> settings = new HashMap<>();
	private volatile int status = 200;
	private volatile boolean hung;
	private HttpServer server;

	@AfterEach
	void cerrar() {
		release.countDown();
		if (server != null) {
			server.stop(0);
		}
	}

	private void serve(boolean tls) throws IOException {
		InetSocketAddress address = new InetSocketAddress(InetAddress.getLoopbackAddress(), 0);
		if (tls) {
			TestCertificate certificate = TestCertificate.shared();
			Map<String, String> api = Map.of("vigia.api.address", "127.0.0.1", "vigia.api.cert",
					certificate.writeCert(tempDir).toString(), "vigia.api.key",
					certificate.writeKey(tempDir).toString());
			HttpsServer https = HttpsServer.create(address, 0);
			https.setHttpsConfigurator(new HttpsConfigurator(ApiSettings.from(api::get).orElseThrow().tls()));
			server = https;
		} else {
			server = HttpServer.create(address, 0);
		}
		server.createContext("/", exchange -> {
			requests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
			headers.add(Map.copyOf(exchange.getRequestHeaders()));
			bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
			if (hung) {
				try {
					release.await();
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
				}
			}
			exchange.getResponseHeaders().set("Location", "/otra");
			exchange.sendResponseHeaders(status, -1);
			exchange.close();
		});
		server.start();
		settings.put(URL, (tls ? "https" : "http") + "://127.0.0.1:" + server.getAddress().getPort());
	}

	private AlertmanagerClient client() {
		return AlertmanagerClient.from(settings::get).orElseThrow();
	}

	private int send(String name) throws IOException, InterruptedException {
		return client().send("VigiaCheck", name, START, END);
	}

	@Test
	void enviaUnaAlertaSolaConSusDosFechas() throws Exception {
		serve(false);

		assertThat(send("web")).isEqualTo(200);

		assertThat(requests).containsExactly("POST /api/v2/alerts");
		assertThat(bodies).containsExactly(
				"[{\"labels\":{\"alertname\":\"VigiaCheck\",\"vigia_name\":\"web\",\"source\":\"vigia\"},"
						+ "\"startsAt\":\"2027-06-10T00:20:00Z\",\"endsAt\":\"2027-07-10T00:20:00Z\"}]");
		assertThat(headers.getFirst()).containsEntry("Content-type", List.of("application/json"))
				.doesNotContainKey("Authorization");
	}

	@ParameterizedTest
	@ValueSource(strings = {"a\",\"source\":\"otro", "barra\\", "dos\nlíneas\t\u0001", "año 🔴", "</script>",
			"a\u2028b"})
	void unNombreRaroNoCambiaLaAlerta(String name) throws Exception {
		serve(false);
		send(name);

		List<Map<String, Map<String, String>>> alerts = new Yaml().load(bodies.getFirst());
		assertThat(alerts).hasSize(1);
		assertThat(alerts.getFirst().get("labels")).containsOnly(Map.entry("alertname", "VigiaCheck"),
				Map.entry("vigia_name", name), Map.entry("source", "vigia"));
	}

	@Test
	void conUnPrefijoEnLaDireccionLoRespeta() throws Exception {
		serve(false);
		settings.put(URL, settings.get(URL) + "/alertas/");
		send("web");

		assertThat(requests).containsExactly("POST /alertas/api/v2/alerts");
	}

	@ParameterizedTest
	@ValueSource(ints = {302, 307, 400, 401, 500})
	void devuelveElCodigoYNoSigueRedirecciones(int answer) throws Exception {
		serve(false);
		status = answer;

		assertThat(send("web")).isEqualTo(answer);
		assertThat(requests).hasSize(1);
	}

	@Test
	void conUsuarioYClaveSeIdentifica() throws Exception {
		serve(false);
		settings.put(USER, "vigia");
		settings.put(PASSWORD, "cláve:" + SECRET);
		send("web");

		assertThat(headers.getFirst()).containsEntry("Authorization", List.of("Basic "
				+ Base64.getEncoder().encodeToString(("vigia:cláve:" + SECRET).getBytes(StandardCharsets.UTF_8))));
	}

	@Test
	void seFiaDeSuCaPropia() throws Exception {
		serve(true);
		settings.put(CA, TestCertificate.shared().writeCert(tempDir).toString());

		assertThat(send("web")).isEqualTo(200);
	}

	@Test
	void unCertificadoDesconocidoNoRecibeNada() throws Exception {
		serve(true);
		settings.put(USER, "vigia");
		settings.put(PASSWORD, SECRET);

		assertThatThrownBy(() -> send("web")).isInstanceOf(IOException.class);
		assertThat(requests).isEmpty();
	}

	@Test
	void sinRespuestaSeRindeEnPocosSegundos() throws Exception {
		serve(false);
		hung = true;
		long start = System.nanoTime();

		assertThatThrownBy(() -> send("web")).isInstanceOf(IOException.class);
		assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(10));
	}

	// --- configuración ---

	@ParameterizedTest
	@NullSource
	@ValueSource(strings = {"", "  "})
	void sinDireccionEstaApagado(String url) {
		settings.put(URL, url);

		assertThat(AlertmanagerClient.from(settings::get)).isEmpty();
	}

	@ParameterizedTest
	@ValueSource(strings = {"https://alertas.example", " https://alertas.example:9093/am ", "http://127.0.0.1:9093",
			"http://localhost:9093", "http://[::1]:9093"})
	void httpsOLoopbackValen(String url) {
		settings.put(URL, url);

		assertThat(AlertmanagerClient.from(settings::get)).isPresent();
	}

	private void isRejected(String setting) {
		Throwable error = catchThrowable(() -> AlertmanagerClient.from(settings::get));

		assertThat(error).isInstanceOf(IllegalStateException.class).hasMessageContaining(setting).hasNoCause();
		assertThat(error.getMessage()).doesNotContain(SECRET);
	}

	@ParameterizedTest
	@ValueSource(strings = {"http://alertas.example/" + SECRET, "http://192.0.2.5:9093/" + SECRET,
			"http://127.0.0.1.alertas.example/" + SECRET, "http://localhost.example/" + SECRET,
			"https://luis:" + SECRET + "@alertas.example", "http://127.0.0.1@alertas.example/" + SECRET,
			"https://alertas.example/?x=" + SECRET, "https://alertas.example/#" + SECRET, "ftp://127.0.0.1/" + SECRET,
			SECRET, "https:///" + SECRET, "https://alertas.example/" + SECRET + " x",
			"https://alertas.example:70000/" + SECRET})
	void unaDireccionQueNoValeFallaSinEnsenarla(String url) {
		settings.put(URL, url);

		isRejected(URL);
	}

	@ParameterizedTest
	@ValueSource(strings = {CA, USER, PASSWORD})
	void algoPuestoSinDireccionEsUnError(String setting) {
		settings.put(setting, SECRET);

		isRejected(URL);
	}

	@Test
	void elUsuarioYLaClaveVanJuntos() {
		settings.put(URL, "https://alertas.example");
		settings.put(USER, SECRET);
		isRejected(PASSWORD);

		settings.remove(USER);
		settings.put(PASSWORD, SECRET);
		isRejected(USER);
	}

	@Test
	void unUsuarioConDosPuntosNoVale() {
		settings.put(URL, "https://alertas.example");
		settings.put(USER, "a:b" + SECRET);
		settings.put(PASSWORD, SECRET);

		isRejected(USER);
	}

	@Test
	void unaCaQueNoSePuedeLeerOSobraEsUnError() throws IOException {
		settings.put(URL, "https://alertas.example");
		settings.put(CA, tempDir.resolve(SECRET).toString());
		isRejected(CA);

		settings.put(CA, Files.writeString(tempDir.resolve("mala.crt"), SECRET).toString());
		isRejected(CA);

		// una clave en lugar del certificado
		settings.put(CA, TestCertificate.shared().writeKey(tempDir).toString());
		isRejected(CA);

		settings.put(URL, "http://127.0.0.1:9093");
		settings.put(CA, TestCertificate.shared().writeCert(tempDir).toString());
		isRejected(CA);
	}
}
