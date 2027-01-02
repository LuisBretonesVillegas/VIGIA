package dev.luisbretones.vigia.heartbeat;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.CopyOnWriteArrayList;

import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import dev.luisbretones.vigia.api.ApiSettings;
import dev.luisbretones.vigia.support.TestCertificate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.catchThrowable;

/** La llamada no dice nada de Luis, y su dirección nunca sale en un error. */
class HeartbeatClientTest {

	private static final String SECRET = "1b2c3d4e-secreto";

	@TempDir
	Path tempDir;

	private final List<String> requests = new CopyOnWriteArrayList<>();
	private final TreeSet<String> headers = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
	private volatile int status = 200;
	private volatile String agent;
	private volatile int bodyLength;
	private HttpsServer server;

	@BeforeEach
	void start() throws IOException {
		TestCertificate certificate = TestCertificate.shared();
		Map<String, String> settings = Map.of("vigia.api.address", "127.0.0.1", "vigia.api.cert",
				certificate.writeCert(tempDir).toString(), "vigia.api.key", certificate.writeKey(tempDir).toString());
		server = HttpsServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
		server.setHttpsConfigurator(new HttpsConfigurator(ApiSettings.from(settings::get).orElseThrow().tls()));
		server.createContext("/", exchange -> {
			requests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
			headers.addAll(exchange.getRequestHeaders().keySet());
			agent = exchange.getRequestHeaders().getFirst("User-Agent");
			bodyLength = exchange.getRequestBody().readAllBytes().length;
			exchange.getResponseHeaders().set("Location", "/otra");
			exchange.sendResponseHeaders(status, -1);
			exchange.close();
		});
		server.start();
	}

	@AfterEach
	void stop() {
		server.stop(0);
	}

	private String url() {
		return "https://127.0.0.1:" + server.getAddress().getPort() + "/" + SECRET;
	}

	private HeartbeatClient client() {
		return HeartbeatClient.trusting(url(), TestCertificate.shared().trusting());
	}

	@Test
	void llamaASuDireccionSinCuerpoNiNadaQueIdentifique() {
		client().run();

		assertThat(requests).containsExactly("GET /" + SECRET);
		assertThat(bodyLength).isZero();
		assertThat(agent).isEqualTo("heartbeat");
		assertThat(headers).isSubsetOf("Host", "User-Agent", "Connection", "Content-Length", "Upgrade",
				"HTTP2-Settings");
	}

	@ParameterizedTest
	@ValueSource(ints = {301, 302, 307, 404, 500})
	void otraRespuestaEsUnFalloYNoSigueRedirecciones(int answer) {
		status = answer;

		Throwable error = catchThrowable(() -> client().run());

		assertThat(error).hasMessageContaining(Integer.toString(answer)).hasNoCause();
		assertThat(error.toString()).doesNotContain(SECRET);
		assertThat(requests).hasSize(1);
	}

	@Test
	void unCertificadoDesconocidoNoRecibeLaDireccion() {
		Throwable error = catchThrowable(() -> HeartbeatClient.from(url()).orElseThrow().run());

		assertThat(error).isInstanceOf(IllegalStateException.class).hasNoCause();
		assertThat(error.toString()).doesNotContain(SECRET);
		assertThat(requests).isEmpty();
	}

	@Test
	void sinRespuestaElErrorNoEnsenaLaDireccion() {
		HeartbeatClient client = client();
		server.stop(0);

		Throwable error = catchThrowable(client::run);

		assertThat(error).isInstanceOf(IllegalStateException.class).hasNoCause();
		assertThat(error.toString()).doesNotContain(SECRET).doesNotContain("127.0.0.1");
	}

	@ParameterizedTest
	@NullSource
	@ValueSource(strings = {"", "  "})
	void sinDireccionEstaApagado(String url) {
		assertThat(HeartbeatClient.from(url)).isEmpty();
	}

	@Test
	void unaDireccionHttpsVale() {
		assertThat(HeartbeatClient.from(" https://latidos.example/ping/" + SECRET + "?x=1 ")).isPresent();
	}

	@ParameterizedTest
	@ValueSource(strings = {"http://latidos.example/" + SECRET, "ftp://latidos.example/" + SECRET, SECRET,
			"https:///" + SECRET, "https:" + SECRET, "https://luis:" + SECRET + "@latidos.example/",
			"https://latidos.example/#" + SECRET, "https://latidos.example/" + SECRET + " x",
			"https://latidos.example/" + SECRET + "\nx", "https://latidos.example:70000/" + SECRET,
			"https://mal_nombre/" + SECRET})
	void unaDireccionQueNoValeFallaSinEnsenarla(String url) {
		Throwable error = catchThrowable(() -> HeartbeatClient.from(url));

		assertThat(error).isInstanceOf(IllegalStateException.class).hasMessageContaining("VIGIA_HEARTBEAT_URL")
				.hasNoCause();
		assertThat(error.getMessage()).doesNotContain("secreto");
	}

	@Test
	void llamarVariasVecesFunciona() {
		HeartbeatClient client = client();

		assertThatCode(() -> {
			client.run();
			client.run();
		}).doesNotThrowAnyException();
		assertThat(requests).hasSize(2);
	}
}
