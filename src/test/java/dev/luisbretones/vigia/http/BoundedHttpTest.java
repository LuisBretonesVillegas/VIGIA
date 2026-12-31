package dev.luisbretones.vigia.http;

import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

class BoundedHttpTest {

	@Test
	void alAgotarseElTiempoCierraLaConexion() throws Exception {
		ExecutorService executor = Executors.newSingleThreadExecutor();
		try (ServerSocket server = new ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"));
				HttpClient client = HttpClient.newHttpClient()) {
			HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.getLocalPort() + "/"))
					.build();
			Future<Throwable> call = executor.submit(() -> catchThrowable(() -> BoundedHttp.send(client, request,
					HttpResponse.BodyHandlers.discarding(), Duration.ofMillis(500))));

			try (Socket connection = server.accept()) {
				connection.setSoTimeout(5000);
				InputStream in = connection.getInputStream();
				in.read(new byte[8192]);
				connection.getOutputStream()
						.write("HTTP/1.1 200 OK\r\nContent-Length: 10\r\n\r\na".getBytes(StandardCharsets.US_ASCII));

				assertThat(closedByClient(in)).as("la conexión se cierra, no se acumula").isTrue();
			}
			assertThat(call.get()).isInstanceOf(HttpTimeoutException.class);
		} finally {
			executor.shutdownNow();
		}
	}

	/** Si sigue abierta, read() agota los 5 s y lanza SocketTimeoutException. */
	private static boolean closedByClient(InputStream in) throws Exception {
		try {
			return in.read() == -1;
		} catch (SocketException e) {
			return true;
		}
	}
}
