package dev.luisbretones.vigia.startup;

import java.io.IOException;
import java.net.ServerSocket;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import dev.luisbretones.vigia.alert.AlertException;
import dev.luisbretones.vigia.alert.AlertNotifier;
import dev.luisbretones.vigia.persistence.OutdatedDatabaseException;
import dev.luisbretones.vigia.support.MutableClock;
import dev.luisbretones.vigia.support.RecordingNotifier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

@ExtendWith(OutputCaptureExtension.class)
class DatabaseWaiterTest {

	private static final String SECRETO = "contrasena-secreta-1234";
	private static final Duration DIEZ_SEGUNDOS = Duration.ofSeconds(10);
	private static final ZoneId MADRID = ZoneId.of("Europe/Madrid");

	private final RecordingNotifier notifier = new RecordingNotifier();
	private final List<Duration> sleeps = new ArrayList<>();
	private MutableClock clock = new MutableClock(Instant.parse("2026-08-10T10:00:00Z"), MADRID);
	private int attempts;

	/** Que un fallo del test no deje interrumpido el hilo para los siguientes. */
	@AfterEach
	void limpiarInterrupcion() {
		Thread.interrupted();
	}

	/** Espera falsa: avanza el reloj en vez de dormir. */
	private void sleep(Duration duration) {
		sleeps.add(duration);
		clock.advance(duration);
	}

	private DatabaseWaiter waiter() {
		return new DatabaseWaiter(notifier, clock, this::sleep);
	}

	/** Un waiter al que interrumpen en la espera número {@code sleepNumber}. */
	private DatabaseWaiter waiterInterruptedAtSleep(int sleepNumber) {
		return new DatabaseWaiter(notifier, clock, duration -> {
			if (sleeps.size() + 1 == sleepNumber) {
				throw new InterruptedException("parada");
			}
			sleep(duration);
		});
	}

	/** La base falla {@code failures} veces y después responde. */
	private Runnable failing(int failures) {
		return () -> {
			attempts++;
			if (attempts <= failures) {
				throw new IllegalStateException("base de datos no disponible");
			}
		};
	}

	/**
	 * Siempre falla. El sexto intento empieza en el segundo 50 y dura {@code last}.
	 */
	private Runnable failingWithSixthLasting(Duration last) {
		return () -> {
			attempts++;
			if (attempts == 6) {
				clock.advance(last);
			}
			throw new IllegalStateException("base de datos no disponible");
		};
	}

	@Test
	void siLaBaseRespondeALaPrimeraNoEsperaNiAvisa() {
		waiter().await(failing(0));

		assertThat(attempts).isEqualTo(1);
		assertThat(sleeps).isEmpty();
		assertThat(notifier.attempts).isEmpty();
	}

	@Test
	void reintentaCada10SegundosHastaQueLaBaseResponde() {
		waiter().await(failing(5));

		assertThat(attempts).isEqualTo(6);
		assertThat(sleeps).hasSize(5).containsOnly(DIEZ_SEGUNDOS);
	}

	@Test
	void siSeRecuperaAntesDelMinutoNoEnviaNada() {
		// fallos en 0, 10, 20, 30 y 40 s; responde en el segundo 50
		waiter().await(failing(5));

		assertThat(notifier.attempts).isEmpty();
	}

	@Test
	void justoAntesDelMinutoNoAvisa() {
		DatabaseWaiter waiter = waiterInterruptedAtSleep(6);

		assertThatIllegalStateException()
				.isThrownBy(() -> waiter.await(failingWithSixthLasting(Duration.ofMillis(9_999))));

		assertThat(attempts).isEqualTo(6);
		assertThat(notifier.attempts).isEmpty();
	}

	@Test
	void justoEnElMinutoAvisaUnaVez() {
		DatabaseWaiter waiter = waiterInterruptedAtSleep(6);

		assertThatIllegalStateException()
				.isThrownBy(() -> waiter.await(failingWithSixthLasting(Duration.ofSeconds(10))));

		assertThat(attempts).isEqualTo(6);
		assertThat(notifier.delivered).hasSize(1);
		assertThat(notifier.delivered.get(0)).contains("Vigía");
	}

	@Test
	void justoDespuesDelMinutoAvisaUnaVez() {
		DatabaseWaiter waiter = waiterInterruptedAtSleep(6);

		assertThatIllegalStateException()
				.isThrownBy(() -> waiter.await(failingWithSixthLasting(Duration.ofMillis(10_001))));

		assertThat(attempts).isEqualTo(6);
		assertThat(notifier.delivered).hasSize(1);
	}

	@Test
	void unaCaidaLargaEnviaUnSoloAvisoYOtroAlRecuperarse() {
		List<Integer> deliveredBeforeEachAttempt = new ArrayList<>();
		Runnable database = failing(60);

		waiter().await(() -> {
			deliveredBeforeEachAttempt.add(notifier.delivered.size());
			database.run();
		});

		assertThat(attempts).isEqualTo(61);
		// antes del último intento, el que funciona, solo había salido un aviso
		assertThat(deliveredBeforeEachAttempt.get(60)).isEqualTo(1);
		assertThat(notifier.delivered).hasSize(2).doesNotHaveDuplicates();
		assertThat(notifier.delivered.get(1)).contains("Vigía");
	}

	@Test
	void elCambioDeHoraNoAdelantaNiRepiteElAviso() {
		// a las 01:00Z del 25-10-2026 el reloj de Madrid retrocede una hora
		clock = new MutableClock(Instant.parse("2026-10-25T00:59:30Z"), MADRID);
		DatabaseWaiter waiter = waiterInterruptedAtSleep(7);
		List<Integer> deliveredBeforeEachAttempt = new ArrayList<>();
		Runnable database = failing(Integer.MAX_VALUE);

		assertThatIllegalStateException().isThrownBy(() -> waiter.await(() -> {
			deliveredBeforeEachAttempt.add(notifier.delivered.size());
			database.run();
		}));

		// intentos en 0..60 s: el del segundo 50 aún no había visto ningún aviso
		assertThat(deliveredBeforeEachAttempt.get(5)).isZero();
		assertThat(notifier.delivered).hasSize(1);
	}

	@Test
	void siElAvisoDeCaidaFallaLoReintentaEnElIntentoSiguiente() {
		List<String> delivered = new ArrayList<>();
		List<Instant> sendTimes = new ArrayList<>();
		AlertNotifier failsOnce = message -> {
			sendTimes.add(clock.instant());
			if (sendTimes.size() == 1) {
				throw new AlertException("Telegram caído (simulado)");
			}
			delivered.add(message);
		};

		// fallos de 0 a 90 s; responde en el segundo 100
		new DatabaseWaiter(failsOnce, clock, this::sleep).await(failing(10));

		assertThat(delivered).hasSize(2).doesNotHaveDuplicates();
		assertThat(sendTimes).hasSize(3);
		assertThat(Duration.between(sendTimes.get(0), sendTimes.get(1))).isEqualTo(DIEZ_SEGUNDOS);
	}

	@Test
	void siElAvisoDeCaidaNuncaSalioNoEnviaLaRecuperacion() {
		List<Boolean> sentAfterRecovery = new ArrayList<>();
		boolean[] recovered = {false};
		AlertNotifier alwaysFails = message -> {
			sentAfterRecovery.add(recovered[0]);
			throw new AlertException("Telegram caído (simulado)");
		};
		Runnable database = failing(10);

		new DatabaseWaiter(alwaysFails, clock, this::sleep).await(() -> {
			database.run();
			recovered[0] = true;
		});

		assertThat(sentAfterRecovery).hasSizeGreaterThanOrEqualTo(2).containsOnly(false);
	}

	@Test
	void siElAvisoDeRecuperacionFallaVigiaArrancaIgual() {
		Runnable database = failing(8);

		waiter().await(() -> {
			database.run();
			notifier.failing = true;
		});

		assertThat(attempts).isEqualTo(9);
		assertThat(notifier.delivered).hasSize(1);
		assertThat(notifier.attempts).hasSizeGreaterThanOrEqualTo(2);
	}

	@Test
	void siLaInterrumpenDejaDeEsperarYRestauraLaInterrupcion() {
		DatabaseWaiter waiter = waiterInterruptedAtSleep(2);

		assertThatIllegalStateException().isThrownBy(() -> waiter.await(failing(Integer.MAX_VALUE)));

		assertThat(Thread.interrupted()).isTrue();
		assertThat(attempts).isEqualTo(2);
		assertThat(notifier.attempts).isEmpty();
	}

	@Test
	void unFalloRealDeConexionNoMuestraLaContrasena(CapturedOutput output) throws IOException {
		int freePort;
		try (ServerSocket socket = new ServerSocket(0)) {
			freePort = socket.getLocalPort();
		}
		String url = "jdbc:postgresql://127.0.0.1:" + freePort + "/vigia?password=" + SECRETO;
		DatabaseWaiter waiter = waiterInterruptedAtSleep(8);

		assertThatIllegalStateException().isThrownBy(
				() -> waiter.await(() -> Flyway.configure().dataSource(url, "vigia_owner", SECRETO).load().migrate()))
				.satisfies(error -> assertThat(error.toString()).doesNotContain(SECRETO));

		assertThat(notifier.delivered).hasSize(1);
		assertThat(notifier.delivered.get(0)).doesNotContain(SECRETO);
		assertThat(output.getAll()).doesNotContain(SECRETO);
	}

	@Test
	void losAvisosNoCopianUnErrorQueContieneLaContrasena() {
		Runnable database = () -> {
			attempts++;
			if (attempts <= 8) {
				throw new IllegalStateException("fallo con password=" + SECRETO,
						new IllegalArgumentException("jdbc:postgresql://host/vigia?password=" + SECRETO));
			}
		};

		waiter().await(database);

		assertThat(notifier.delivered).hasSize(2);
		assertThat(notifier.delivered).noneMatch(message -> message.contains(SECRETO));
	}

	private static final String ATRASADA = "🔴 Vigía no está vigilando: su base de datos no está en la versión que"
			+ " necesita. Ejecuta: systemctl start vigia-migrate";
	private static final String CAIDA = "🔴 Vigía no está vigilando: no puede usar su base de datos. Sigue"
			+ " reintentando.";
	private static final String VUELVE = "🟢 Vigía vuelve a vigilar: la base de datos ya responde.";

	/** Un intento por letra: C caída, A atrasada. Acabadas las letras, responde. */
	private Runnable sequence(String causes, List<List<String>> deliveredBeforeEachAttempt) {
		return () -> {
			deliveredBeforeEachAttempt.add(List.copyOf(notifier.delivered));
			if (attempts++ < causes.length()) {
				if (causes.charAt(attempts - 1) == 'A') {
					throw new OutdatedDatabaseException();
				}
				throw new IllegalStateException("base de datos no disponible");
			}
		};
	}

	@Test
	void conLaBaseAtrasadaAvisaAlMinutoConLaOrdenYSeRecuperaConUnSoloVerde() {
		List<List<String>> before = new ArrayList<>();

		waiter().await(sequence("A".repeat(60), before));

		// el intento 7 empieza en el segundo 60: antes no había salido nada
		assertThat(before.get(6)).isEmpty();
		assertThat(before.get(7)).containsExactly(ATRASADA);
		assertThat(notifier.delivered).containsExactly(ATRASADA, VUELVE);
	}

	@Test
	void conLaBaseAtrasadaMenosDeUnMinutoNoAvisa() {
		waiter().await(sequence("AAAAAA", new ArrayList<>()));

		assertThat(notifier.attempts).isEmpty();
	}

	@Test
	void siTrasLaCaidaAvisadaVuelveAtrasadaAvisaSinEsperarOtroMinuto() {
		List<List<String>> before = new ArrayList<>();

		waiter().await(sequence("CCCCCCCCAA", before));

		assertThat(before.get(8)).containsExactly(CAIDA);
		assertThat(before.get(9)).containsExactly(CAIDA, ATRASADA);
		assertThat(notifier.delivered).containsExactly(CAIDA, ATRASADA, VUELVE);
	}

	@Test
	void siLasCausasSeAlternanNoSeRepiteNingunAviso() {
		waiter().await(sequence("CCCCCCC" + "AC".repeat(30), new ArrayList<>()));

		assertThat(notifier.delivered).containsExactly(CAIDA, ATRASADA, VUELVE);
	}

	@Test
	void siEmpiezaAtrasadaYSeAlternaNingunAvisoSeRepite() {
		waiter().await(sequence("AAAAAAA" + "CA".repeat(30), new ArrayList<>()));

		assertThat(notifier.delivered).startsWith(ATRASADA).endsWith(VUELVE).doesNotHaveDuplicates()
				.isSubsetOf(ATRASADA, CAIDA, VUELVE);
	}

	@Test
	void siLaCausaCambiaAntesDelMinutoSoloAvisaDeLaActual() {
		waiter().await(sequence("CCCAAAAA", new ArrayList<>()));

		assertThat(notifier.delivered).containsExactly(ATRASADA, VUELVE);
	}

	@Test
	void siElAvisoDeBaseAtrasadaFallaLoReintenta() {
		List<String> delivered = new ArrayList<>();
		int[] sends = {0};
		AlertNotifier failsOnce = message -> {
			if (sends[0]++ == 0) {
				throw new AlertException("Telegram caído (simulado)");
			}
			delivered.add(message);
		};

		new DatabaseWaiter(failsOnce, clock, this::sleep).await(sequence("A".repeat(10), new ArrayList<>()));

		assertThat(delivered).containsExactly(ATRASADA, VUELVE);
	}

	@Test
	void cadaIntentoConLaBaseAtrasadaDejaLaOrdenEnElLog(CapturedOutput output) {
		waiter().await(sequence("AAA", new ArrayList<>()));

		assertThat(output.getAll().lines().filter(line -> line.contains("systemctl start vigia-migrate"))).hasSize(3);
	}
}
