package dev.luisbretones.vigia.regression;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ScheduledExecutorService;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import dev.luisbretones.vigia.config.CheckDefinition;
import dev.luisbretones.vigia.config.CheckType;
import dev.luisbretones.vigia.scheduler.CheckScheduler;
import dev.luisbretones.vigia.state.SavedState;
import dev.luisbretones.vigia.state.ServiceStatus;
import dev.luisbretones.vigia.support.InMemoryStateStore;
import dev.luisbretones.vigia.support.RecordingNotifier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/**
 * Un check de intervalo largo sigue "fallando" hasta su siguiente pasada. Eso
 * no son tres fallos de la base: con ella ya sana no puede salir el aviso.
 */
class OneFailedSaveDoesNotCauseDatabaseAlertTest {

	private final RecordingNotifier notifier = new RecordingNotifier();
	private final InMemoryStateStore store = new InMemoryStateStore();
	private HttpServer web;
	private Runnable check;
	private Runnable database;

	@BeforeEach
	void arrancar() throws IOException {
		web = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
		web.createContext("/", exchange -> {
			exchange.sendResponseHeaders(200, -1);
			exchange.close();
		});
		web.start();
		ScheduledExecutorService checks = mock(ScheduledExecutorService.class);
		ScheduledExecutorService databaseExecutor = mock(ScheduledExecutorService.class);
		CheckScheduler scheduler = new CheckScheduler(notifier, store, checks);
		// estaba caído: la primera pasada trae una recuperación que guardar, y
		// mientras no se guarde no hay envío ni segundo intento
		scheduler.start(
				List.of(new CheckDefinition("web", CheckType.HTTP,
						"http://127.0.0.1:" + web.getAddress().getPort() + "/", 300, 1)),
				Map.of("web", new SavedState(ServiceStatus.DOWN, null)));
		scheduler.watchDatabase(() -> {
		}, databaseExecutor);
		check = captured(checks);
		database = captured(databaseExecutor);
	}

	@AfterEach
	void parar() {
		web.stop(0);
	}

	private static Runnable captured(ScheduledExecutorService executor) {
		ArgumentCaptor<Runnable> task = ArgumentCaptor.forClass(Runnable.class);
		verify(executor).scheduleWithFixedDelay(task.capture(), anyLong(), anyLong(), any());
		return task.getValue();
	}

	/** Las pasadas de la base que caben en un intervalo de 300 s. */
	private void databasePasses() {
		for (int i = 0; i < 10; i++) {
			database.run();
		}
	}

	@Test
	void unSoloGuardadoFallidoNoAvisaDeLaBase() {
		store.failing = true;
		check.run();
		assertThat(store.attempts).hasSize(1);
		store.failing = false;

		databasePasses();

		assertThat(notifier.attempts).isEmpty();
		check.run();
		databasePasses();
		assertThat(notifier.attempts).singleElement().asString().contains("web se ha recuperado");
	}

	@Test
	void dosPasadasFallidasDelCheckTampocoAvisan() {
		store.failing = true;
		check.run();
		databasePasses();
		check.run();
		databasePasses();
		assertThat(store.attempts).hasSize(2);
		assertThat(notifier.attempts).isEmpty();
		store.failing = false;

		check.run();
		databasePasses();

		assertThat(notifier.attempts).singleElement().asString().contains("web se ha recuperado");
	}
}
