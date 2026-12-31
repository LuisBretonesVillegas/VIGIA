package dev.luisbretones.vigia.regression;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import dev.luisbretones.vigia.check.CheckResult;
import dev.luisbretones.vigia.check.HttpCheck;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Un servicio que manda las cabeceras y deja el cuerpo a medias no puede
 * bloquear el check: con dos así se ocupaban los dos hilos y no se vigilaba
 * nada.
 */
class HungResponseBodyTest {

	@Test
	void unCuerpoAMediasEsUnFalloDentroDelTiempoMaximo() throws Exception {
		HttpServer web = hungServer();
		ExecutorService executor = Executors.newSingleThreadExecutor();
		try {
			HttpCheck check = new HttpCheck("http://127.0.0.1:" + web.getAddress().getPort() + "/",
					Duration.ofSeconds(1));
			Future<CheckResult> running = executor.submit(check::run);

			CheckResult result = running.get(8, TimeUnit.SECONDS);

			assertThat(result.success()).isFalse();
			assertThat(result.message()).containsIgnoringCase("timeout");
		} finally {
			executor.shutdownNow();
			web.stop(0);
		}
	}

	private static HttpServer hungServer() throws IOException {
		HttpServer web = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
		web.createContext("/", exchange -> {
			exchange.sendResponseHeaders(200, 10);
			exchange.getResponseBody().write('a');
			exchange.getResponseBody().flush();
		});
		web.start();
		return web;
	}
}
