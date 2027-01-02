package dev.luisbretones.vigia.heartbeat;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Optional;

import javax.net.ssl.SSLContext;

import dev.luisbretones.vigia.http.BoundedHttp;

/**
 * Llama al servicio externo que avisa si deja de recibir llamadas. La dirección
 * es un secreto: quien la tenga puede fingir que Vigía vive. Ningún error la
 * enseña.
 */
public final class HeartbeatClient implements Runnable {

	private static final Duration TIMEOUT = Duration.ofSeconds(10);

	private final HttpRequest request;
	private final HttpClient client;

	private HeartbeatClient(String url, HttpClient.Builder client) {
		// sin él, Java diría su versión
		this.request = HttpRequest.newBuilder(parse(url)).header("User-Agent", "heartbeat").GET().build();
		this.client = client.connectTimeout(TIMEOUT).followRedirects(HttpClient.Redirect.NEVER).build();
	}

	/** Vacío si no hay dirección: el latido está apagado. */
	public static Optional<HeartbeatClient> from(String url) {
		return url == null || url.isBlank()
				? Optional.empty()
				: Optional.of(new HeartbeatClient(url, HttpClient.newBuilder()));
	}

	static HeartbeatClient trusting(String url, SSLContext tls) {
		return new HeartbeatClient(url, HttpClient.newBuilder().sslContext(tls));
	}

	private static URI parse(String url) {
		try {
			URI uri = new URI(url.strip());
			if ("https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null && uri.getRawUserInfo() == null
					&& uri.getRawFragment() == null && uri.getPort() <= 65535) {
				return uri;
			}
		} catch (URISyntaxException e) {
			// sin la causa: su mensaje lleva la dirección
		}
		throw new IllegalStateException(
				"VIGIA_HEARTBEAT_URL no es válida: debe ser una dirección https completa, sin usuario ni #");
	}

	/** Un latido. Si falla, lanza un error cuyo mensaje se puede escribir. */
	@Override
	public void run() {
		int status;
		try {
			status = BoundedHttp.send(client, request, HttpResponse.BodyHandlers.discarding(), TIMEOUT).statusCode();
		} catch (IOException e) {
			throw new IllegalStateException("fallo de red: " + e.getClass().getSimpleName());
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new IllegalStateException("interrumpido");
		}
		if (status < 200 || status > 299) {
			throw new IllegalStateException("el servicio respondió HTTP " + status);
		}
	}
}
