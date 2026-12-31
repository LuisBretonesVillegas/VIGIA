package dev.luisbretones.vigia.regression;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import dev.luisbretones.vigia.config.CheckDefinition;
import dev.luisbretones.vigia.config.CheckType;
import dev.luisbretones.vigia.scheduler.CheckScheduler;
import dev.luisbretones.vigia.support.InMemoryStateStore;
import dev.luisbretones.vigia.support.RecordingNotifier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Parar Vigía interrumpe los checks a medias. Eso no dice nada del servicio: si
 * contara como fallo, cada parada podría guardar y avisar de una caída falsa.
 */
class InterruptedCheckOnShutdownTest {

	@Test
	@Timeout(20)
	void pararVigiaConUnCheckAMediasNoGuardaNiAvisaDeUnaCaida() throws Exception {
		InMemoryStateStore store = new InMemoryStateStore();
		RecordingNotifier notifier = new RecordingNotifier();
		ScheduledExecutorService executor = Executors.newScheduledThreadPool(1);
		CheckScheduler scheduler = new CheckScheduler(notifier, store, executor);

		// acepta la conexión y no contesta nunca: el check se queda esperando
		try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
			server.setSoTimeout((int) Duration.ofSeconds(8).toMillis());
			String target = "http://127.0.0.1:" + server.getLocalPort() + "/";
			scheduler.start(List.of(new CheckDefinition("web", CheckType.HTTP, target, 3600, 1)), Map.of());

			try (Socket client = server.accept()) {
				assertThat(client.getInputStream().read()).as("la petición ha empezado").isPositive();
				scheduler.stop();
				assertThat(executor.awaitTermination(8, TimeUnit.SECONDS)).isTrue();
			}
		} finally {
			executor.shutdownNow();
		}

		assertThat(store.attempts).isEmpty();
		assertThat(notifier.attempts).isEmpty();
	}
}
