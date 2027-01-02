package dev.luisbretones.vigia.alertmanager;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.UnaryOperator;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

import org.springframework.boot.ssl.pem.PemContent;

import dev.luisbretones.vigia.http.BoundedHttp;

/**
 * La API v2 de Alertmanager. Ningún error enseña la dirección, el usuario ni la
 * clave.
 */
public final class AlertmanagerClient implements Mirror {

	private static final Duration TIMEOUT = Duration.ofSeconds(5);
	private static final String URL = "VIGIA_ALERTMANAGER_URL";
	private static final String CA = "VIGIA_ALERTMANAGER_CA";
	private static final String USER = "VIGIA_ALERTMANAGER_USER";
	private static final String PASSWORD = "VIGIA_ALERTMANAGER_PASSWORD";
	private static final Set<String> LOOPBACK = Set.of("127.0.0.1", "localhost", "[::1]");

	private final HttpRequest.Builder request;
	private final HttpClient client;

	private AlertmanagerClient(HttpRequest.Builder request, HttpClient client) {
		this.request = request;
		this.client = client;
	}

	/** Vacío si no hay dirección. Algo puesto sin ella es un error. */
	public static Optional<AlertmanagerClient> from(UnaryOperator<String> setting) {
		String url = value(setting, URL);
		String ca = value(setting, CA);
		String user = value(setting, USER);
		String password = value(setting, PASSWORD);
		if (url == null) {
			if (ca != null || user != null || password != null) {
				throw new IllegalStateException("el espejo de Alertmanager está a medias: falta " + URL);
			}
			return Optional.empty();
		}
		if ((user == null) != (password == null)) {
			throw new IllegalStateException(
					"el espejo de Alertmanager está a medias: falta " + (user == null ? USER : PASSWORD));
		}
		// en la autenticación básica, los dos puntos separan el usuario de la clave
		if (user != null && user.contains(":")) {
			throw new IllegalStateException(USER + " no puede llevar dos puntos");
		}
		URI address = address(url);
		HttpRequest.Builder request = HttpRequest.newBuilder(address).header("User-Agent", "vigia")
				.header("Content-Type", "application/json");
		if (user != null) {
			request.header("Authorization", "Basic "
					+ Base64.getEncoder().encodeToString((user + ":" + password).getBytes(StandardCharsets.UTF_8)));
		}
		HttpClient.Builder client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(TIMEOUT)
				.followRedirects(HttpClient.Redirect.NEVER);
		if (ca != null) {
			if (!"https".equalsIgnoreCase(address.getScheme())) {
				throw new IllegalStateException(CA + " sobra: la dirección no es https");
			}
			client.sslContext(trusting(ca));
		}
		return Optional.of(new AlertmanagerClient(request, client.build()));
	}

	private static String value(UnaryOperator<String> setting, String name) {
		String value = setting.apply(name);
		return value == null || value.isBlank() ? null : value;
	}

	private static URI address(String url) {
		try {
			URI uri = new URI(url.strip().replaceAll("/+$", "") + "/api/v2/alerts");
			boolean safe = "https".equalsIgnoreCase(uri.getScheme())
					|| "http".equalsIgnoreCase(uri.getScheme()) && LOOPBACK.contains(String.valueOf(uri.getHost()));
			if (uri.getHost() != null && safe && uri.getRawUserInfo() == null && uri.getRawQuery() == null
					&& uri.getRawFragment() == null && uri.getPort() <= 65535) {
				return uri;
			}
		} catch (URISyntaxException e) {
			// sin la causa: su mensaje lleva la dirección
		}
		throw new IllegalStateException(
				URL + " no es válida: debe ser https, o http solo en este mismo equipo," + " sin usuario, ? ni #");
	}

	/** Solo se fía de esa CA, y de ninguna de las del sistema. */
	private static SSLContext trusting(String path) {
		try {
			List<X509Certificate> certificates = PemContent.load(Path.of(path)).getCertificates();
			KeyStore trusted = KeyStore.getInstance(KeyStore.getDefaultType());
			trusted.load(null, null);
			for (X509Certificate certificate : certificates) {
				trusted.setCertificateEntry("ca" + trusted.size(), certificate);
			}
			if (trusted.size() > 0) {
				TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
				trust.init(trusted);
				SSLContext context = SSLContext.getInstance("TLS");
				context.init(null, trust.getTrustManagers(), null);
				return context;
			}
		} catch (IOException | GeneralSecurityException | RuntimeException e) {
			// sin la causa: su mensaje puede llevar lo leído
		}
		throw new IllegalStateException(CA + ": no se puede leer un certificado PEM en ese archivo");
	}

	@Override
	public int send(String alertname, String name, Instant startsAt, Instant endsAt)
			throws IOException, InterruptedException {
		String body = "[{\"labels\":{\"alertname\":" + json(alertname) + ",\"vigia_name\":" + json(name)
				+ ",\"source\":\"vigia\"},\"startsAt\":" + json(startsAt.toString()) + ",\"endsAt\":"
				+ json(endsAt.toString()) + "}]";
		HttpRequest post = request.copy().POST(HttpRequest.BodyPublishers.ofString(body)).build();
		return BoundedHttp.send(client, post, HttpResponse.BodyHandlers.discarding(), TIMEOUT).statusCode();
	}

	private static String json(String text) {
		StringBuilder json = new StringBuilder("\"");
		text.chars().forEach(c -> {
			if (c == '"' || c == '\\') {
				json.append('\\').append((char) c);
			} else if (Character.isISOControl(c)) {
				json.append(String.format("\\u%04x", c));
			} else {
				json.append((char) c);
			}
		});
		return json.append('"').toString();
	}
}
