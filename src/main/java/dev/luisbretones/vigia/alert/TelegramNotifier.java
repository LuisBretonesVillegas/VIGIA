package dev.luisbretones.vigia.alert;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.regex.Pattern;

import dev.luisbretones.vigia.http.BoundedHttp;

/**
 * Envía alertas con el método sendMessage del Bot API de Telegram. El token
 * jamás debe aparecer en logs ni en mensajes de excepción.
 */
public final class TelegramNotifier implements AlertNotifier {

	public static final String DEFAULT_API_BASE = "https://api.telegram.org";
	private static final Duration TIMEOUT = Duration.ofSeconds(10);
	private static final Pattern TOKEN_FORMAT = Pattern.compile("[0-9]+:[A-Za-z0-9_-]+");

	private final String token;
	private final String chatId;
	private final URI endpoint;
	private final HttpClient client;

	public TelegramNotifier(String token, String chatId) {
		this(token, chatId, DEFAULT_API_BASE);
	}

	TelegramNotifier(String token, String chatId, String apiBase) {
		if (token == null || token.isBlank()) {
			throw new IllegalArgumentException("token de Telegram vacío");
		}
		// URI.create enseñaría el token entero en su error
		if (!TOKEN_FORMAT.matcher(token).matches()) {
			throw new IllegalArgumentException("VIGIA_TG_TOKEN no tiene la forma de un token de Telegram");
		}
		if (chatId == null || chatId.isBlank()) {
			throw new IllegalArgumentException("chat ID de Telegram vacío");
		}
		this.token = token;
		this.chatId = chatId.trim();
		this.endpoint = URI.create(apiBase + "/bot" + token + "/sendMessage");
		this.client = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();
	}

	@Override
	public void send(String message) {
		String body = "chat_id=" + URLEncoder.encode(chatId, StandardCharsets.UTF_8) + "&text="
				+ URLEncoder.encode(message, StandardCharsets.UTF_8);
		HttpRequest request = HttpRequest.newBuilder(endpoint)
				.header("Content-Type", "application/x-www-form-urlencoded")
				.POST(HttpRequest.BodyPublishers.ofString(body)).build();
		try {
			HttpResponse<String> response = BoundedHttp.send(client, request, HttpResponse.BodyHandlers.ofString(),
					TIMEOUT);
			if (response.statusCode() != 200) {
				String error = "Telegram devolvió HTTP " + response.statusCode() + ": "
						+ truncate(redact(response.body()));
				throw response.statusCode() == 400 ? new RejectedTextException(error) : new AlertException(error);
			}
		} catch (IOException e) {
			throw new AlertException("fallo de red enviando a Telegram: " + redact(e.getMessage()));
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new AlertException("envío a Telegram interrumpido");
		}
	}

	/** Antes de recortar: un token partido por el corte ya no se reconocería. */
	private String redact(String text) {
		return text == null ? "" : text.replace(token, "***").replaceAll("\\p{Cc}", " ");
	}

	private static String truncate(String text) {
		if (text == null) {
			return "";
		}
		return text.length() > 200 ? text.substring(0, 200) + "…" : text;
	}
}
