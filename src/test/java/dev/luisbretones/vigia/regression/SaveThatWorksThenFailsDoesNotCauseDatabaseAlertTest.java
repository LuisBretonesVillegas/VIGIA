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

import dev.luisbretones.vigia.alert.AlertException;
import dev.luisbretones.vigia.alert.AlertNotifier;
import dev.luisbretones.vigia.config.CheckDefinition;
import dev.luisbretones.vigia.config.CheckType;
import dev.luisbretones.vigia.scheduler.CheckScheduler;
import dev.luisbretones.vigia.support.InMemoryStateStore;
import dev.luisbretones.vigia.support.RecordingNotifier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/**
 * En su tercera pasada un check guarda bien, envía y falla al guardar otra vez.
 * Con la sonda sana eso no es una caída de la base.
 */
class SaveThatWorksThenFailsDoesNotCauseDatabaseAlertTest {

	private final RecordingNotifier telegram = new RecordingNotifier();
	private final InMemoryStateStore store = new InMemoryStateStore();
	private boolean telegramDown = true;
	private HttpServer web;
	private Runnable check;
	private Runnable database;

	private final AlertNotifier notifier = message -> {
		if (telegramDown) {
			throw new AlertException("Telegram caído (simulado)");
		}
		telegram.send(message);
		// nada más enviar, el guardado vuelve a fallar
		store.failing = true;
	};

	@BeforeEach
	void arrancar() throws IOException {
		web = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
		web.createContext("/", exchange -> {
			exchange.sendResponseHeaders(500, -1);
			exchange.close();
		});
		web.start();
		ScheduledExecutorService checks = mock(ScheduledExecutorService.class);
		ScheduledExecutorService databaseExecutor = mock(ScheduledExecutorService.class);
		CheckScheduler scheduler = new CheckScheduler(notifier, store, checks);
		scheduler.start(List.of(new CheckDefinition("web", CheckType.HTTP,
				"http://127.0.0.1:" + web.getAddress().getPort() + "/", 300, 1)), Map.of());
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

	private void databasePasses() {
		for (int i = 0; i < 10; i++) {
			database.run();
		}
	}

	@Test
	void fallaFallaSaleYFallaEnLaTerceraPasadaSinAvisarDeLaBase() {
		store.failing = true;
		check.run();
		databasePasses();
		check.run();
		databasePasses();

		store.failing = false;
		telegramDown = false;
		check.run();
		databasePasses();

		assertThat(store.attempts).as("dos fallidos y, en la tercera, uno que sale y otro que falla").hasSize(4);
		assertThat(store.saved).hasSize(1);
		assertThat(telegram.delivered).singleElement().asString().contains("web está DOWN");
	}
}
