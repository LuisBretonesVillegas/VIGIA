package dev.luisbretones.vigia.support;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CopyOnWriteArrayList;

import com.sun.net.httpserver.HttpServer;
import org.yaml.snakeyaml.Yaml;

/**
 * Alertmanager simulado: junta los envíos como la v0.35.1 ({@code provider/mem}
 * y {@code Merge}) y los olvida al reiniciarse. Solo escucha en loopback.
 */
public final class FakeAlertmanager implements AutoCloseable {

	private record Alert(Instant startsAt, Instant endsAt) {
		boolean resolved(Instant now) {
			return !endsAt.isAfter(now);
		}
	}

	private final Clock clock;
	private final HttpServer server;
	private final Map<String, Alert> alerts = new HashMap<>();
	/** Cada paso de activa a resuelta: lo que se notificaría como resuelto. */
	public final List<String> resolvedNotices = new CopyOnWriteArrayList<>();
	public final List<String> bodies = new CopyOnWriteArrayList<>();
	public volatile int status = 200;

	public FakeAlertmanager(Clock clock) {
		this.clock = clock;
		try {
			server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
		server.createContext("/", exchange -> {
			String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
			int answer = status;
			if (!exchange.getRequestMethod().equals("POST")
					|| !exchange.getRequestURI().toString().equals("/api/v2/alerts")) {
				answer = 404;
			} else if (answer == 200) {
				bodies.add(body);
				receive(body);
			}
			exchange.sendResponseHeaders(answer, -1);
			exchange.close();
		});
		server.start();
	}

	public String url() {
		return "http://127.0.0.1:" + server.getAddress().getPort();
	}

	@SuppressWarnings("unchecked") // la forma la fija el contrato: otra cosa rompe el test
	private synchronized void receive(String body) {
		Instant now = clock.instant();
		for (Map<String, Object> alert : (List<Map<String, Object>>) new Yaml().load(body)) {
			Map<String, String> labels = (Map<String, String>) alert.get("labels");
			if (!"vigia".equals(labels.get("source"))) {
				throw new AssertionError("sin source: " + body);
			}
			String key = labels.get("alertname") + "/" + labels.get("vigia_name");
			Alert received = new Alert(Instant.parse((String) alert.get("startsAt")),
					Instant.parse((String) alert.get("endsAt")));
			Alert old = alerts.get(key);
			Alert kept = old != null && overlaps(received, old) ? merge(old, received, now) : received;
			alerts.put(key, kept);
			if (old != null && !old.resolved(now) && kept.resolved(now)) {
				resolvedNotices.add(key);
			}
		}
	}

	private static boolean overlaps(Alert received, Alert old) {
		return received.endsAt().isAfter(old.startsAt()) && received.endsAt().isBefore(old.endsAt())
				|| received.startsAt().isAfter(old.startsAt()) && received.startsAt().isBefore(old.endsAt());
	}

	private static Alert merge(Alert old, Alert received, Instant now) {
		Instant start = old.startsAt().isBefore(received.startsAt()) ? old.startsAt() : received.startsAt();
		boolean oldCounts = received.resolved(now) ? old.resolved(now) : true;
		Instant end = oldCounts && old.endsAt().isAfter(received.endsAt()) ? old.endsAt() : received.endsAt();
		return new Alert(start, end);
	}

	/** Las activas, como "VigiaCheck/web". */
	public synchronized Set<String> firing() {
		Set<String> firing = new TreeSet<>();
		alerts.forEach((key, alert) -> {
			if (!alert.resolved(clock.instant())) {
				firing.add(key);
			}
		});
		return firing;
	}

	public synchronized Instant startOf(String key) {
		return alerts.get(key).startsAt();
	}

	/** Al reiniciar olvida las alertas. */
	public synchronized void restart() {
		alerts.clear();
	}

	/** Lo recibido desde la última vez, como "VigiaCheck/web". */
	public synchronized List<String> drain() {
		List<String> names = new ArrayList<>();
		for (String body : bodies) {
			names.add(body.replaceAll("(?s).*\"alertname\":\"([^\"]*)\",\"vigia_name\":\"([^\"]*)\".*", "$1/$2"));
		}
		bodies.clear();
		return names;
	}

	@Override
	public void close() {
		server.stop(0);
	}
}
