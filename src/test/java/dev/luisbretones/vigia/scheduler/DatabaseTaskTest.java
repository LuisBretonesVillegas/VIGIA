package dev.luisbretones.vigia.scheduler;

import java.sql.SQLException;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.turbo.TurboFilter;
import ch.qos.logback.core.spi.FilterReply;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.slf4j.Marker;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.DataAccessResourceFailureException;

import dev.luisbretones.vigia.alert.AlertNotifier;
import dev.luisbretones.vigia.support.RecordingNotifier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.awaitility.Awaitility.await;

@ExtendWith(OutputCaptureExtension.class)
class DatabaseTaskTest {

	static final String CAIDA = "🔴 Vigía no puede usar su base de datos. HTTP y ping se siguen vigilando."
			+ " Las recuperaciones esperan a que vuelva.";
	static final String VUELTA = "🟢 Vigía vuelve a usar su base de datos.";

	private final RecordingNotifier notifier = new RecordingNotifier();
	private final AtomicInteger probes = new AtomicInteger();
	private volatile Runnable failure;

	private final Runnable probe = () -> {
		probes.incrementAndGet();
		Runnable current = failure;
		if (current != null) {
			current.run();
		}
	};

	private final DatabaseTask task = new DatabaseTask(probe, notifier);

	@AfterEach
	void quitarInterrupcion() {
		Thread.interrupted();
	}

	private static Runnable throwing(Class<? extends Throwable> type) {
		return MonitorTaskErrorTest.throwing(type);
	}

	private void fail(int passes) {
		failure = throwing(IllegalStateException.class);
		run(passes);
	}

	private void succeed(int passes) {
		failure = null;
		run(passes);
	}

	private void run(int passes) {
		for (int i = 0; i < passes; i++) {
			task.run();
		}
	}

	@Test
	void dosFallosSeguidosNoAvisanYElTerceroSi() {
		fail(2);
		assertThat(notifier.attempts).isEmpty();

		fail(1);

		assertThat(notifier.delivered).containsExactly(CAIDA);
		assertThat(probes).hasValue(3);
	}

	@Test
	void unaCaidaLargaDaUnSoloAvisoYUnaSolaRecuperacion() {
		fail(50);
		assertThat(notifier.delivered).containsExactly(CAIDA);

		succeed(50);

		assertThat(notifier.attempts).containsExactly(CAIDA, VUELTA);
	}

	@Test
	void trasRecuperarseOtraCaidaVuelveAExigirTresFallos() {
		fail(3);
		succeed(1);
		fail(2);
		assertThat(notifier.delivered).containsExactly(CAIDA, VUELTA);

		fail(1);

		assertThat(notifier.delivered).containsExactly(CAIDA, VUELTA, CAIDA);
	}

	@Test
	void siVaYVieneSinTresFallosSeguidosNoSaleNingunAviso() {
		for (int i = 0; i < 100; i++) {
			fail(2);
			succeed(1);
			fail(1);
			succeed(1);
		}

		assertThat(probes).hasValue(500);
		assertThat(notifier.attempts).isEmpty();
	}

	@Test
	void conTelegramCaidoReintentaSinRepetir() {
		notifier.failing = true;
		fail(5);
		assertThat(notifier.attempts).containsExactly(CAIDA, CAIDA, CAIDA);

		notifier.failing = false;
		fail(5);

		assertThat(notifier.delivered).containsExactly(CAIDA);
	}

	@Test
	void caidaYRecuperacionSinEnviarSalenJuntasYEnOrden() {
		notifier.failing = true;
		fail(3);
		succeed(2);

		notifier.failing = false;
		succeed(3);

		assertThat(notifier.delivered).containsExactly(AlertText.append(CAIDA, VUELTA));
	}

	@ParameterizedTest
	@ValueSource(classes = {IllegalStateException.class, OutOfMemoryError.class, NoClassDefFoundError.class})
	void loQueLanceLaSondaCuentaComoFalloYNoEscapa(Class<? extends Throwable> type) {
		failure = throwing(type);

		for (int i = 0; i < 3; i++) {
			assertThatCode(task::run).doesNotThrowAnyException();
		}

		assertThat(notifier.delivered).containsExactly(CAIDA);
	}

	@ParameterizedTest
	@ValueSource(classes = {IllegalStateException.class, OutOfMemoryError.class, NoClassDefFoundError.class})
	void unaSondaQueLanzaNoCancelaLaTareaProgramada(Class<? extends Throwable> type) {
		failure = throwing(type);

		scheduled(task, future -> {
			await().atMost(Duration.ofSeconds(5)).until(() -> probes.get() >= 6);
			assertThat(notifier.delivered).containsExactly(CAIDA);
			failure = null;
			await().atMost(Duration.ofSeconds(5)).until(() -> notifier.delivered.contains(VUELTA));
			assertThat(future.isDone()).isFalse();
		});
	}

	@ParameterizedTest
	@ValueSource(classes = {IllegalStateException.class, OutOfMemoryError.class, NoClassDefFoundError.class})
	void unEnvioQueLanzaFueraDeLaSondaNoCancelaLaTarea(Class<? extends Throwable> type) {
		AtomicInteger sends = new AtomicInteger();
		AlertNotifier broken = message -> {
			if (sends.incrementAndGet() <= 3) {
				throwing(type).run();
			}
			notifier.send(message);
		};
		failure = throwing(IllegalStateException.class);

		scheduled(new DatabaseTask(probe, broken), future -> {
			await().atMost(Duration.ofSeconds(5)).until(() -> notifier.delivered.contains(CAIDA));
			failure = null;
			await().atMost(Duration.ofSeconds(5)).until(() -> notifier.delivered.contains(VUELTA));
			assertThat(future.isDone()).isFalse();
		});

		assertThat(notifier.delivered).containsExactly(CAIDA, VUELTA);
	}

	@ParameterizedTest
	@ValueSource(classes = {IllegalStateException.class, OutOfMemoryError.class, NoClassDefFoundError.class})
	void unLogQueFallaNoImpideElAvisoNiCancelaLaTarea(Class<? extends Throwable> type) {
		AtomicInteger failedLogs = new AtomicInteger();
		failure = throwing(IllegalStateException.class);

		try (BrokenLog log = new BrokenLog(() -> {
			failedLogs.incrementAndGet();
			throwing(type).run();
		})) {
			scheduled(task, future -> {
				await().atMost(Duration.ofSeconds(5)).until(() -> notifier.delivered.contains(CAIDA));
				failure = null;
				await().atMost(Duration.ofSeconds(5)).until(() -> notifier.delivered.contains(VUELTA));
				assertThat(future.isDone()).isFalse();
			});
		}

		assertThat(failedLogs.get()).as("líneas de log que fallaron").isPositive();
	}

	@Test
	void niElAvisoNiElLogEnsenanLaUrlElUsuarioNiLaContrasena(CapturedOutput output) {
		String secret = "jdbc:postgresql://servidor-secreto/vigia?user=usuario-secreto&password=clave-secreta";
		failure = () -> {
			throw new DataAccessResourceFailureException(secret, new SQLException(secret, "08006"));
		};

		run(4);

		assertThat(notifier.attempts).containsExactly(CAIDA);
		assertThat(output.getAll()).contains("DataAccessResourceFailureException (SQLState 08006)")
				.doesNotContain("servidor-secreto").doesNotContain("usuario-secreto").doesNotContain("clave-secreta");
	}

	@Test
	void conElHiloInterrumpidoNoCuentaComoFalloNiAvisa() {
		failure = () -> {
			Thread.currentThread().interrupt();
			throw new IllegalStateException("sonda interrumpida");
		};
		run(10);
		assertThat(notifier.attempts).isEmpty();
		Thread.interrupted();

		fail(2);
		assertThat(notifier.attempts).as("los interrumpidos no han contado").isEmpty();
		fail(1);

		assertThat(notifier.delivered).containsExactly(CAIDA);
	}

	private interface Body {
		void accept(ScheduledFuture<?> future);
	}

	private static void scheduled(DatabaseTask task, Body body) {
		ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor();
		try {
			body.accept(executor.scheduleWithFixedDelay(task, 0, 10, TimeUnit.MILLISECONDS));
		} finally {
			executor.shutdownNow();
		}
	}

	/** Hace fallar el log de DatabaseTask. Hay que cerrarlo: es global. */
	private static final class BrokenLog extends TurboFilter implements AutoCloseable {
		private final LoggerContext context = (LoggerContext) LoggerFactory.getILoggerFactory();
		private final Runnable onLog;

		BrokenLog(Runnable onLog) {
			this.onLog = onLog;
			context.addTurboFilter(this);
		}

		@Override
		public FilterReply decide(Marker marker, Logger logger, Level level, String format, Object[] params,
				Throwable error) {
			if (format != null && logger.getName().equals(DatabaseTask.class.getName())) {
				onLog.run();
			}
			return FilterReply.NEUTRAL;
		}

		@Override
		public void close() {
			context.getTurboFilterList().remove(this);
		}
	}
}
