package dev.luisbretones.vigia.alert;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/** Solo un 400 dice algo del mensaje: los demás se arreglan esperando. */
class TelegramNotifierRejectionTest {

	private static final String TOKEN = "123456:AAtoken_secreto-inventado-para-el-test";

	@ParameterizedTest
	@CsvSource({"400,true", "401,false", "403,false", "404,false", "429,false", "500,false", "502,false"})
	void distingueElRechazoDelTexto(int status, boolean rejected) throws IOException {
		HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		server.createContext("/", exchange -> {
			byte[] bytes = ("Bad Request " + TOKEN).getBytes(StandardCharsets.UTF_8);
			exchange.sendResponseHeaders(status, bytes.length);
			exchange.getResponseBody().write(bytes);
			exchange.close();
		});
		server.start();
		try {
			TelegramNotifier notifier = new TelegramNotifier(TOKEN, "42",
					"http://127.0.0.1:" + server.getAddress().getPort());

			Throwable error = catchThrowable(() -> notifier.send("hola"));

			assertThat(error).isInstanceOf(AlertException.class).hasMessageContaining(Integer.toString(status));
			assertThat(error instanceof RejectedTextException).isEqualTo(rejected);
			assertThat(error.getMessage()).doesNotContain("AAtoken");
		} finally {
			server.stop(0);
		}
	}
}
