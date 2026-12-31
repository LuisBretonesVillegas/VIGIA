package dev.luisbretones.vigia.http;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Petición HTTP con un tiempo máximo para la respuesta completa. El de
 * {@link HttpRequest} deja de contar al llegar las cabeceras: un cuerpo a
 * medias bloquearía el hilo para siempre.
 */
public final class BoundedHttp {

	private BoundedHttp() {
	}

	public static <T> HttpResponse<T> send(HttpClient client, HttpRequest request, HttpResponse.BodyHandler<T> handler,
			Duration timeout) throws IOException, InterruptedException {
		CompletableFuture<HttpResponse<T>> response = client.sendAsync(request, handler);
		try {
			return response.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
		} catch (TimeoutException e) {
			throw new HttpTimeoutException("sin respuesta completa en " + timeout.toMillis() + " ms");
		} catch (ExecutionException e) {
			if (e.getCause() instanceof IOException cause) {
				throw cause;
			}
			// sin su mensaje ni su traza: pueden llevar texto elegido por el servidor
			throw new IOException("respuesta HTTP no válida: " + e.getCause().getClass().getSimpleName());
		} finally {
			// si ya ha terminado no hace nada; si no, corta la petición
			response.cancel(true);
		}
	}
}
