package dev.luisbretones.vigia.support;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.UUID;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;

/**
 * Cliente a mano: así se puede mandar también lo que un cliente normal no deja.
 */
public final class ApiClient {

	private final int port;
	private final SSLContext tls;

	public ApiClient(int port, SSLContext tls) {
		this.port = port;
		this.tls = tls;
	}

	public static int freePort() {
		try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
			return socket.getLocalPort();
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	public static String sha256(String token) {
		try {
			return HexFormat.of()
					.formatHex(MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.US_ASCII)));
		} catch (NoSuchAlgorithmException e) {
			throw new AssertionError(e);
		}
	}

	public SSLSocket connect() throws IOException {
		SSLSocket socket = (SSLSocket) tls.getSocketFactory().createSocket(InetAddress.getLoopbackAddress(), port);
		socket.setSoTimeout(40_000);
		return socket;
	}

	public Socket connectPlain() throws IOException {
		Socket socket = new Socket(InetAddress.getLoopbackAddress(), port);
		socket.setSoTimeout(40_000);
		return socket;
	}

	/** La respuesta entera, tal cual. */
	public String raw(String request) throws IOException {
		try (SSLSocket socket = connect()) {
			socket.getOutputStream().write(request.getBytes(StandardCharsets.ISO_8859_1));
			socket.getOutputStream().flush();
			return new String(socket.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
		}
	}

	public static String request(String method, String path, String headers, String body) {
		return method + " " + path + " HTTP/1.1\r\nHost: vigia\r\n" + headers + "Content-Length: " + body.length()
				+ "\r\n\r\n" + body;
	}

	public static String bearer(String token) {
		return "Authorization: Bearer " + token + "\r\n";
	}

	public static String body(UUID runId, Instant finishedAt) {
		return "run_id=" + runId + "&finished_at=" + finishedAt.getEpochSecond();
	}

	public static int status(String response) {
		return response.isEmpty() ? 0 : Integer.parseInt(response.split(" ")[1]);
	}

	public int post(String path, String token, String body) throws IOException {
		return status(raw(request("POST", path, bearer(token), body)));
	}
}
