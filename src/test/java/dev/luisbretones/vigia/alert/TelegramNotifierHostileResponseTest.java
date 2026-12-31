package dev.luisbretones.vigia.alert;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.assertj.core.api.Assertions.catchThrowable;

/** Lo que responda Telegram, o quien se ponga en medio, no es de fiar. */
class TelegramNotifierHostileResponseTest {

	private static final String TOKEN = "123456:AAtoken_secreto-inventado-para-el-test";

	private HttpServer server;

	@AfterEach
	void stopServer() {
		if (server != null) {
			server.stop(0);
		}
	}

	private TelegramNotifier notifierAgainst(HttpHandler handler) throws IOException {
		server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		server.createContext("/", handler);
		server.start();
		return new TelegramNotifier(TOKEN, "42", "http://127.0.0.1:" + server.getAddress().getPort());
	}

	private Throwable errorWithBody(String body) throws IOException {
		TelegramNotifier notifier = notifierAgainst(exchange -> {
			byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
			exchange.sendResponseHeaders(502, bytes.length);
			exchange.getResponseBody().write(bytes);
			exchange.close();
		});
		return catchThrowable(() -> notifier.send("hola"));
	}

	@Test
	void unTokenPartidoPorElCorteTampocoSeFiltra() throws IOException {
		Throwable error = errorWithBody("x".repeat(170) + TOKEN);

		assertThat(error).isInstanceOf(AlertException.class).hasMessageContaining("502");
		assertThat(error.getMessage()).doesNotContain("AAtoken");
	}

	@Test
	void elErrorNoLlevaCaracteresDeControl() throws IOException {
		Throwable error = errorWithBody("a\u001b[2J\nlinea falsa");

		assertThat(error).isInstanceOf(AlertException.class).hasMessageContaining("linea falsa");
		assertThat(error.getMessage()).doesNotContain("\u001b").doesNotContain("\n");
	}

	@Test
	void unaRespuestaAMediasNoBloqueaElEnvio() throws IOException {
		TelegramNotifier notifier = notifierAgainst(exchange -> {
			exchange.sendResponseHeaders(200, 10);
			exchange.getResponseBody().write('a');
			exchange.getResponseBody().flush();
		});
		ExecutorService executor = Executors.newSingleThreadExecutor();
		try {
			assertThat(executor.submit(() -> catchThrowable(() -> notifier.send("hola"))))
					.succeedsWithin(Duration.ofSeconds(15)).isInstanceOf(AlertException.class);
		} finally {
			executor.shutdownNow();
		}
	}

	@Test
	void unTokenConGuionesYGuionesBajosEsValido() {
		assertThatNoException().isThrownBy(() -> new TelegramNotifier("123456:AA_bb-cc", "42"));
	}
}
