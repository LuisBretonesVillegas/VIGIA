package dev.luisbretones.vigia.regression;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import dev.luisbretones.vigia.config.CheckDefinition;
import dev.luisbretones.vigia.config.CheckType;
import dev.luisbretones.vigia.scheduler.CheckScheduler;
import dev.luisbretones.vigia.state.SavedState;
import dev.luisbretones.vigia.state.ServiceStatus;
import dev.luisbretones.vigia.state.StateStore;
import dev.luisbretones.vigia.support.RecordingNotifier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Con la base colgada, un guardado bloquea el check varios intervalos. Al
 * desbloquearse no deben salir de golpe las pasadas atrasadas: tres fallos en
 * milisegundos no son tres fallos separados por el intervalo.
 */
class SlowDatabaseDoesNotCauseCheckBurstTest {

	private static final int INTERVAL_SECONDS = 1;
	private static final int THRESHOLD = 3;
	private static final Duration BLOCKED = Duration.ofMillis(4200);
	private static final Duration BLIP = Duration.ofMillis(500);

	/** Momento en que se desbloquea la base y empieza el parpadeo; 0, aún no. */
	private volatile long unblockedAt;
	private final AtomicInteger checksDuringBlip = new AtomicInteger();
	private final AtomicInteger checksAfterBlip = new AtomicInteger();

	@Test
	void trasUnBloqueoLargoUnParpadeoNoSeTomaPorUnaCaida() throws IOException {
		HttpServer web = blinkingService();
		RecordingNotifier notifier = new RecordingNotifier();
		CheckScheduler scheduler = new CheckScheduler(notifier, storeBlockedOnFirstSave(),
				Executors.newScheduledThreadPool(1));
		CheckDefinition definition = new CheckDefinition("web", CheckType.HTTP,
				"http://127.0.0.1:" + web.getAddress().getPort() + "/", INTERVAL_SECONDS, THRESHOLD);

		try {
			// el primer check es una recuperación, y guardarla se queda bloqueada
			scheduler.start(List.of(definition), Map.of("web", new SavedState(ServiceStatus.DOWN, null)));
			await().atMost(Duration.ofSeconds(15)).until(() -> checksAfterBlip.get() >= 2);
		} finally {
			scheduler.stop();
			web.stop(0);
		}

		assertThat(checksDuringBlip.get()).as("checks en medio segundo, con un intervalo de 1 s")
				.isLessThanOrEqualTo(1);
		assertThat(notifier.delivered).hasSize(1);
		assertThat(notifier.delivered.get(0)).contains("recuperado");
	}

	/** Responde siempre, salvo el medio segundo posterior al desbloqueo. */
	private HttpServer blinkingService() throws IOException {
		HttpServer web = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
		web.createContext("/", exchange -> {
			int status = 200;
			if (unblockedAt != 0) {
				if (System.nanoTime() - unblockedAt < BLIP.toNanos()) {
					checksDuringBlip.incrementAndGet();
					status = 500;
				} else {
					checksAfterBlip.incrementAndGet();
				}
			}
			exchange.sendResponseHeaders(status, -1);
			exchange.close();
		});
		web.start();
		return web;
	}

	private StateStore storeBlockedOnFirstSave() {
		return new StateStore() {
			@Override
			public Map<String, SavedState> loadAll() {
				return Map.of();
			}

			@Override
			public void save(String checkName, SavedState state) {
				if (unblockedAt != 0) {
					return;
				}
				try {
					new CountDownLatch(1).await(BLOCKED.toMillis(), TimeUnit.MILLISECONDS);
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
				}
				unblockedAt = System.nanoTime();
			}

			@Override
			public void resetMissing(Collection<String> configuredNames) {
				throw new AssertionError("el scheduler no debe llamar a resetMissing");
			}
		};
	}
}
