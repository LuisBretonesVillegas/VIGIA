package dev.luisbretones.vigia.api;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.time.Clock;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * El servidor TLS de la API, con sus propios hilos. Si se llenan, cierra la
 * conexión: nunca usa los de los checks ni los de los avisos.
 */
public final class CheckinServer {

	private static final Logger log = LoggerFactory.getLogger(CheckinServer.class);
	private static final int THREADS = 4;
	private static final int QUEUE = 16;
	private static final int MAX_CONNECTIONS = 32;
	// de sobra para un guardado con todos sus tiempos máximos
	private static final int STOP_SECONDS = 20;

	static {
		// el JDK las lee una sola vez, al usar su servidor por primera vez. Las de
		// tiempo, en segundos
		System.setProperty("sun.net.httpserver.maxReqTime", "5");
		// cuenta también la espera al guardado: con menos, su 503 no llegaría a salir
		System.setProperty("sun.net.httpserver.maxRspTime", "30");
		System.setProperty("sun.net.httpserver.maxReqHeaderSize", "8192");
		System.setProperty("jdk.httpserver.maxConnections", Integer.toString(MAX_CONNECTIONS));
	}

	private final ApiSettings settings;
	private final CheckinHandler handler;
	private HttpsServer server;
	private ExecutorService workers;
	private boolean stopped;

	public CheckinServer(ApiSettings settings, Map<String, TokenHash> tokens, CheckinReceiver receiver, Clock clock) {
		this(settings, tokens, receiver, clock, System::nanoTime);
	}

	CheckinServer(ApiSettings settings, Map<String, TokenHash> tokens, CheckinReceiver receiver, Clock clock,
			LongSupplier nanoTime) {
		this(settings, tokens, receiver, clock, nanoTime, null);
	}

	/** Con metrics null, {@code /metrics} no existe. */
	public CheckinServer(ApiSettings settings, Map<String, TokenHash> tokens, CheckinReceiver receiver, Clock clock,
			MetricsEndpoint metrics) {
		this(settings, tokens, receiver, clock, System::nanoTime, metrics);
	}

	CheckinServer(ApiSettings settings, Map<String, TokenHash> tokens, CheckinReceiver receiver, Clock clock,
			LongSupplier nanoTime, MetricsEndpoint metrics) {
		this.settings = settings;
		this.handler = new CheckinHandler(tokens, receiver, clock, nanoTime, metrics);
	}

	/** Si ya está abierta o se ha parado, no hace nada. */
	public synchronized void open() {
		if (server != null || stopped) {
			return;
		}
		HttpsServer created;
		try {
			created = HttpsServer.create(new InetSocketAddress(settings.address(), settings.port()), MAX_CONNECTIONS);
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
		workers = new ThreadPoolExecutor(THREADS, THREADS, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(QUEUE),
				task -> {
					Thread thread = new Thread(task, "api");
					thread.setDaemon(true);
					return thread;
				});
		try {
			created.setHttpsConfigurator(new HttpsConfigurator(settings.tls()));
			created.createContext("/", handler);
			created.setExecutor(workers);
			created.start();
		} catch (Throwable e) {
			// el JDK no suelta el puerto de un servidor sin arrancar: hará falta reiniciar
			// Vigía
			workers.shutdown();
			throw e;
		}
		server = created;
		log.info("API abierta en {}:{}", settings.address().getHostAddress(), settings.port());
	}

	/** Deja terminar el guardado que esté a medias, con su respuesta. */
	public synchronized void stop() {
		stopped = true;
		if (server == null) {
			return;
		}
		handler.stop();
		// sin interrumpir: cortaría el guardado
		workers.shutdown();
		try {
			if (!workers.awaitTermination(STOP_SECONDS, TimeUnit.SECONDS)) {
				log.warn("la API se cierra con una petición a medias");
			}
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
		server.stop(0);
		server = null;
	}
}
