package dev.luisbretones.vigia.api;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.IntSupplier;
import java.util.function.LongSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import dev.luisbretones.vigia.job.RunOutcome;
import dev.luisbretones.vigia.persistence.DatabaseErrors;

/**
 * El contrato de la API. Todas las respuestas van sin cuerpo, y de lo recibido
 * no se escribe nada en el log.
 */
final class CheckinHandler implements HttpHandler {

	private static final Logger log = LoggerFactory.getLogger(CheckinHandler.class);
	private static final Pattern ROUTE = Pattern.compile("/api/v1/checkins/([^/]++)(/fail|/start)?");
	private static final int PER_MINUTE_BY_IP = 30;
	private static final int PER_MINUTE_BY_JOB = 10;
	private static final int MAX_IPS = 1024;
	private static final Duration MAX_AGE = Duration.ofMinutes(15);
	private static final Duration MAX_AHEAD = Duration.ofMinutes(5);
	private static final int SAVE_WAIT_SECONDS = 5;

	private final JobTokens tokens;
	private final CheckinReceiver receiver;
	private final Clock clock;
	private final RateLimiter byIp;
	private final RateLimiter byJob;
	// aparte: los inicios no gastan el límite de los finales de su trabajo
	private final RateLimiter startsByJob;
	private final DeniedLog denied;
	// un guardado a la vez: la API usa una sola conexión con la base
	private final ReentrantLock saving = new ReentrantLock();
	private volatile boolean stopping;

	CheckinHandler(Map<String, TokenHash> tokens, CheckinReceiver receiver, Clock clock, LongSupplier nanoTime) {
		this.tokens = new JobTokens(tokens);
		this.receiver = receiver;
		this.clock = clock;
		this.byIp = new RateLimiter(PER_MINUTE_BY_IP, MAX_IPS, nanoTime);
		this.byJob = new RateLimiter(PER_MINUTE_BY_JOB, Math.max(1, tokens.size()), nanoTime);
		this.startsByJob = new RateLimiter(PER_MINUTE_BY_JOB, Math.max(1, tokens.size()), nanoTime);
		this.denied = new DeniedLog(nanoTime);
	}

	/** Desde ahora no empieza ningún guardado. El que esté a medias termina. */
	void stop() {
		stopping = true;
	}

	@Override
	public void handle(HttpExchange exchange) {
		try (exchange) {
			int status;
			try {
				status = respond(exchange);
			} catch (Throwable e) {
				// ni un Error puede salir de aquí: la petición quedaría sin respuesta
				logSafely(() -> log.error("la API no pudo atender una petición: {}", DatabaseErrors.describe(e)));
				status = 503;
			}
			// cada aviso es una sola petición: así no quedan conexiones abiertas
			exchange.getResponseHeaders().set("Connection", "close");
			exchange.sendResponseHeaders(status, -1);
		} catch (Throwable e) {
			// el cliente se ha ido: si su aviso se guardó, al repetirlo recibe un 204
			logSafely(() -> log.debug("respuesta de la API sin entregar: {}", e.getClass().getSimpleName()));
		}
	}

	private int respond(HttpExchange exchange) {
		denied.writeIfDue();
		long wait = byIp.secondsToWait(exchange.getRemoteAddress().getAddress().getHostAddress());
		if (wait > 0) {
			return tooMany(exchange, wait);
		}
		String path = exchange.getRequestURI().getRawPath();
		Matcher route = ROUTE.matcher(path == null ? "" : path);
		if (!route.matches() || exchange.getRequestURI().getRawQuery() != null) {
			return 404;
		}
		if (!exchange.getRequestMethod().equals("POST")) {
			exchange.getResponseHeaders().set("Allow", "POST");
			return 405;
		}
		String jobId = route.group(1);
		if (!tokens.accepts(jobId, exchange.getRequestHeaders().get("Authorization"))) {
			denied.add();
			return 401;
		}
		boolean start = "/start".equals(route.group(2));
		wait = (start ? startsByJob : byJob).secondsToWait(jobId);
		if (wait > 0) {
			return tooMany(exchange, wait);
		}
		byte[] bytes;
		try {
			bytes = exchange.getRequestBody().readNBytes(CheckinBody.MAX_BYTES + 1);
		} catch (IOException e) {
			// cortado a medias o con trozos mal formados
			return 400;
		}
		if (bytes.length > CheckinBody.MAX_BYTES) {
			return 413;
		}
		if (start) {
			UUID runId = CheckinBody.parseStart(bytes);
			return runId == null ? 400 : save(jobId, () -> {
				receiver.start(jobId, runId);
				return 204;
			});
		}
		CheckinBody body = CheckinBody.parse(bytes);
		RunOutcome outcome = route.group(2) == null ? RunOutcome.SUCCESS : RunOutcome.FAIL;
		if (body == null || outcome == RunOutcome.FAIL && body.bytes() != null) {
			return 400;
		}
		Instant now = clock.instant();
		if (body.finishedAt().isBefore(now.minus(MAX_AGE)) || body.finishedAt().isAfter(now.plus(MAX_AHEAD))) {
			return 422;
		}
		return save(jobId,
				() -> switch (receiver.receive(jobId, body.runId(), outcome, body.finishedAt(), body.bytes())) {
					case NEW, REPEATED_SAME -> 204;
					case REPEATED_DIFFERENT -> 409;
					case SIZE_MISSING -> 422;
				});
	}

	private static int tooMany(HttpExchange exchange, long seconds) {
		exchange.getResponseHeaders().set("Retry-After", Long.toString(seconds));
		return 429;
	}

	/** saved guarda el aviso y devuelve el código de la respuesta. */
	private int save(String jobId, IntSupplier saved) {
		try {
			if (!saving.tryLock(SAVE_WAIT_SECONDS, TimeUnit.SECONDS)) {
				return 503;
			}
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return 503;
		}
		try {
			if (stopping) {
				return 503;
			}
			return saved.getAsInt();
		} catch (RuntimeException e) {
			logSafely(() -> log.error("no se pudo guardar un aviso del trabajo '{}': {}", jobId,
					DatabaseErrors.describe(e)));
			return 503;
		} finally {
			saving.unlock();
		}
	}

	/** Un fallo del log no puede cambiar la respuesta. */
	private static void logSafely(Runnable line) {
		try {
			line.run();
		} catch (Throwable e) {
			System.err.println("Vigía no pudo escribir una línea en el log");
		}
	}
}
