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
 * La tercera pasada fallida de un check tiene dos guardados: el primero falla y
 * el segundo, tras enviar, sale. Ese check ya no está fallando: el aviso de la
 * base no puede ponerse a alternar rojo y verde con ella sana.
 */
class DatabaseAlertDoesNotFlapTest {

	private static final String DATABASE_DOWN = "🔴 Vigía no puede usar su base de datos. HTTP y ping se siguen"
			+ " vigilando. Las recuperaciones esperan a que vuelva.";
	private static final String DATABASE_BACK = "🟢 Vigía vuelve a usar su base de datos.";

	private final RecordingNotifier telegram = new RecordingNotifier();
	private final InMemoryStateStore store = new InMemoryStateStore();
	private boolean telegramDownForServices = true;
	private boolean probeFailing;
	private Runnable onServiceAlertSent = () -> {
	};
	private HttpServer web;
	private Runnable check;
	private Runnable database;

	private final AlertNotifier notifier = message -> {
		boolean service = message.contains("web");
		if (service && telegramDownForServices) {
			throw new AlertException("Telegram caído (simulado)");
		}
		telegram.send(message);
		if (service) {
			onServiceAlertSent.run();
		}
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
			if (probeFailing) {
				throw new IllegalStateException("base caída (simulado)");
			}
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

	/** En la tercera pasada Telegram vuelve y, nada más enviar, también la base. */
	private void thirdPassEndsWellAfterFailing() {
		telegramDownForServices = false;
		onServiceAlertSent = () -> {
			store.failing = false;
			probeFailing = false;
		};
		check.run();
		assertThat(store.attempts).as("dos guardados fallidos antes y uno que falla y otro que sale").hasSize(4);
		assertThat(store.saved).hasSize(1);
	}

	@Test
	void conLaBaseSanaDespuesNoSaleNingunAvisoDeLaBase() {
		store.failing = true;
		check.run();
		check.run();

		thirdPassEndsWellAfterFailing();
		databasePasses();

		assertThat(telegram.delivered).singleElement().asString().contains("web está DOWN");
	}

	@Test
	void trasUnaCaidaRealDeLaBaseSaleUnSoloRojoYUnSoloVerde() {
		store.failing = true;
		probeFailing = true;
		check.run();
		databasePasses();
		check.run();
		databasePasses();
		assertThat(telegram.delivered).containsExactly(DATABASE_DOWN);

		thirdPassEndsWellAfterFailing();
		databasePasses();

		assertThat(telegram.delivered).filteredOn(text -> !text.contains("web")).containsExactly(DATABASE_DOWN,
				DATABASE_BACK);
	}
}
