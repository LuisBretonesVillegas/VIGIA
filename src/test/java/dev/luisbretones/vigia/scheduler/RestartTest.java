package dev.luisbretones.vigia.scheduler;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.jdbc.core.JdbcTemplate;

import dev.luisbretones.vigia.check.CheckResult;
import dev.luisbretones.vigia.config.CheckDefinition;
import dev.luisbretones.vigia.config.CheckType;
import dev.luisbretones.vigia.persistence.JdbcStateStore;
import dev.luisbretones.vigia.state.SavedState;
import dev.luisbretones.vigia.state.ServiceStatus;
import dev.luisbretones.vigia.support.InMemoryStateStore;
import dev.luisbretones.vigia.support.RecordingNotifier;
import dev.luisbretones.vigia.support.TestPostgres;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.awaitility.Awaitility.await;

/**
 * Reinicios de Vigía contra PostgreSQL real: cada {@link Vigia} es un proceso
 * nuevo que solo comparte la base de datos con el anterior.
 */
@ExtendWith(OutputCaptureExtension.class)
class RestartTest {

	private static final SavedState UP = new SavedState(ServiceStatus.UP, null);
	private static final SavedState DOWN = new SavedState(ServiceStatus.DOWN, null);
	private static final CheckResult OK = CheckResult.ok(5, "HTTP 200");
	private static final CheckResult FALLO = CheckResult.failure(10, "HTTP 500");

	private final RecordingNotifier notifier = new RecordingNotifier();
	private final Map<String, CheckResult> results = new HashMap<>();
	private TestPostgres database;

	@BeforeEach
	void crearBase() {
		database = TestPostgres.migratedDatabase();
	}

	/** Apunta las tareas en vez de programarlas: las pasadas las da el test. */
	private static final class ManualExecutor extends ScheduledThreadPoolExecutor {
		final List<Runnable> tasks = new ArrayList<>();

		ManualExecutor() {
			super(1);
		}

		@Override
		public ScheduledFuture<?> scheduleWithFixedDelay(Runnable command, long initialDelay, long delay,
				TimeUnit unit) {
			tasks.add(command);
			return null;
		}
	}

	private final class Vigia {
		private final ManualExecutor executor = new ManualExecutor();

		Vigia(int threshold, String... names) {
			JdbcStateStore store = new JdbcStateStore(database.app());
			store.resetMissing(List.of(names));
			List<CheckDefinition> definitions = Stream.of(names).map(name -> definition(name, threshold)).toList();
			new CheckScheduler(notifier, store, executor, definition -> () -> results.get(definition.name()))
					.start(definitions, store.loadAll());
			assertThat(executor.tasks).hasSize(names.length);
		}

		void pasadas(int times) {
			for (int i = 0; i < times; i++) {
				executor.tasks.forEach(Runnable::run);
			}
		}
	}

	private static CheckDefinition definition(String name, int threshold) {
		return new CheckDefinition(name, CheckType.HTTP, "https://ejemplo.com", 1, threshold);
	}

	/** Deja el check caído y con la alerta de caída ya enviada. */
	private void caidaYaAvisada(String name) {
		results.put(name, FALLO);
		new Vigia(1, name).pasadas(1);
		assertThat(notifier.delivered).hasSize(1);
		assertThat(database.row(name)).isEqualTo(DOWN);
		notifier.delivered.clear();
		notifier.attempts.clear();
	}

	@Test
	void caidoAntesYDespuesDelReinicioNoAlertaDeNuevo() {
		caidaYaAvisada("web");

		new Vigia(3, "web").pasadas(10);

		assertThat(notifier.attempts).isEmpty();
		assertThat(database.row("web")).isEqualTo(DOWN);
	}

	@Test
	void siRespondeTrasElReinicioEnviaUnaSolaRecuperacion() {
		caidaYaAvisada("web");
		results.put("web", OK);

		new Vigia(3, "web").pasadas(5);
		new Vigia(3, "web").pasadas(5);

		assertThat(notifier.attempts).hasSize(1);
		assertThat(notifier.delivered.get(0)).contains("web").contains("recuperado");
		assertThat(database.row("web")).isEqualTo(UP);
	}

	@Test
	void unCheckEnUpQueCaeTrasElReinicioAlertaJustoEnElUmbral() {
		new JdbcStateStore(database.app()).save("web", UP);
		results.put("web", FALLO);
		Vigia restarted = new Vigia(3, "web");

		restarted.pasadas(2);
		assertThat(notifier.attempts).isEmpty();
		restarted.pasadas(1);
		assertThat(notifier.delivered).hasSize(1);
		restarted.pasadas(3);
		assertThat(notifier.attempts).hasSize(1);
	}

	@Test
	void losFallosAcumuladosSinLlegarADownSeOlvidanAlReiniciar() {
		results.put("web", FALLO);
		new Vigia(3, "web").pasadas(2);
		assertThat(database.row("web")).as("PENDING_DOWN no se guarda").isNull();

		Vigia restarted = new Vigia(3, "web");
		restarted.pasadas(2);
		assertThat(notifier.attempts).isEmpty();
		restarted.pasadas(1);

		assertThat(notifier.delivered).hasSize(1);
	}

	@Test
	void laAlertaPendienteSeEnviaUnaVezTrasReiniciarYSeBorra() {
		results.put("web", FALLO);
		notifier.failing = true;
		new Vigia(1, "web").pasadas(3);
		String pending = notifier.attempts.get(0);
		assertThat(notifier.attempts).hasSize(1);
		assertThat(database.row("web")).isEqualTo(new SavedState(ServiceStatus.DOWN, pending));

		notifier.failing = false;
		new Vigia(1, "web").pasadas(3);
		assertThat(notifier.delivered).containsExactly(pending);
		assertThat(database.row("web")).isEqualTo(DOWN);

		new Vigia(1, "web").pasadas(3);
		assertThat(notifier.delivered).hasSize(1);
	}

	@Test
	void unCheckNuevoSinFilaEmpiezaEnUpYSinAlerta() {
		results.put("nuevo", OK);

		new Vigia(1, "nuevo").pasadas(3);

		assertThat(notifier.attempts).isEmpty();
		assertThat(database.row("nuevo")).isNull();
	}

	@Test
	void elEstadoDeUnCheckNoAfectaAOtro() {
		caidaYaAvisada("caido");
		new JdbcStateStore(database.app()).save("pendiente", new SavedState(ServiceStatus.DOWN, "aviso de pendiente"));
		results.put("pendiente", FALLO);
		results.put("sano", OK);

		new Vigia(1, "caido", "pendiente", "sano").pasadas(2);
		assertThat(notifier.attempts).containsExactly("aviso de pendiente");

		results.put("caido", OK);
		new Vigia(1, "caido", "pendiente", "sano").pasadas(2);

		assertThat(notifier.attempts).hasSize(2);
		assertThat(notifier.attempts.get(1)).contains("caido").contains("recuperado");
		assertThat(database.row("caido")).isEqualTo(UP);
		assertThat(database.row("pendiente")).isEqualTo(DOWN);
	}

	@Test
	void siLaTablaDesapareceUnRatoAlertaIgualYGuardaCuandoVuelve(CapturedOutput output) {
		results.put("web", FALLO);
		Vigia vigia = new Vigia(1, "web");
		JdbcTemplate sql = new JdbcTemplate(database.owner());
		sql.execute("ALTER TABLE check_state RENAME TO check_state_fuera");

		assertThatNoException().isThrownBy(() -> vigia.pasadas(2));
		assertThat(notifier.delivered).hasSize(1);
		sql.execute("ALTER TABLE check_state_fuera RENAME TO check_state");
		vigia.pasadas(1);

		assertThat(database.row("web")).isEqualTo(DOWN);
		assertThat(notifier.attempts).hasSize(1);
		assertThat(output.getAll()).doesNotContain(TestPostgres.APP_PASSWORD);
	}

	@Test
	void unaBaseQueFallaSiempreNoCancelaElCheckProgramado() {
		InMemoryStateStore broken = new InMemoryStateStore();
		broken.failing = true;
		AtomicInteger executions = new AtomicInteger();
		ScheduledExecutorService executor = Executors.newScheduledThreadPool(1);
		CheckScheduler scheduler = new CheckScheduler(notifier, broken, executor, definition -> () -> {
			// alterna caída y recuperación: cada pasada intenta guardar
			return executions.incrementAndGet() % 2 == 1 ? FALLO : OK;
		});

		try {
			scheduler.start(List.of(definition("web", 1)), Map.of());

			await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(notifier.delivered).hasSize(3));
		} finally {
			scheduler.stop();
		}
	}

	// --- 17: cae y se recupera mientras el envío falla

	@Test
	void caidaYRecuperacionSinEnviarSalenJuntasTrasReiniciar() {
		notifier.failing = true;
		Vigia first = new Vigia(1, "web");
		results.put("web", FALLO);
		first.pasadas(1);
		results.put("web", OK);
		first.pasadas(1);

		notifier.failing = false;
		new Vigia(1, "web").pasadas(3);

		assertThat(notifier.delivered).hasSize(1);
		String[] lines = notifier.delivered.get(0).split("\n");
		assertThat(lines).hasSize(2);
		assertThat(lines[0]).contains("web").contains("DOWN");
		assertThat(lines[1]).contains("web").contains("recuperado");
		assertThat(database.row("web")).isEqualTo(UP);
	}

	@Test
	void reinicioEntreLaCaidaYLaRecuperacionConElEnvioFallandoNoPierdeNada() {
		notifier.failing = true;
		results.put("web", FALLO);
		new Vigia(1, "web").pasadas(1);
		String down = notifier.attempts.get(0);

		results.put("web", OK);
		new Vigia(1, "web").pasadas(1);
		assertThat(database.row("web").pendingAlert()).startsWith(down + "\n");

		notifier.failing = false;
		new Vigia(1, "web").pasadas(2);

		assertThat(notifier.delivered).hasSize(1);
		assertThat(notifier.delivered.get(0)).startsWith(down + "\n").contains("recuperado");
	}

	@Test
	void conReiniciosDePorMedioElTextoTampocoPasaDelTope() {
		notifier.failing = true;
		String first = null;
		for (int i = 0; i < 100; i++) {
			results.put("web", CheckResult.failure(1, "error-" + i));
			new Vigia(1, "web").pasadas(1);
			if (first == null) {
				first = notifier.attempts.get(0);
			}
			results.put("web", CheckResult.ok(i, "ok"));
			new Vigia(1, "web").pasadas(1);
		}

		String pending = database.row("web").pendingAlert();
		assertThat(pending.length()).isLessThanOrEqualTo(4000);
		assertThat(pending).startsWith(first + "\n");
		assertThat(pending).contains("error-99");
		assertThat(pending.substring(pending.lastIndexOf('\n') + 1)).contains("recuperado").contains(" 99 ms");
	}

	// --- 18: checks que ya no están en la configuración

	@Test
	void unCheckRetiradoNoEnviaNadaYSiVuelveEmpiezaEnUp() {
		JdbcStateStore store = new JdbcStateStore(database.app());
		store.save("retirado", new SavedState(ServiceStatus.DOWN, "aviso viejo"));
		results.put("web", OK);

		new Vigia(1, "web").pasadas(3);
		assertThat(notifier.attempts).isEmpty();
		assertThat(database.row("retirado")).isEqualTo(UP);

		results.put("retirado", OK);
		new Vigia(2, "web", "retirado").pasadas(2);
		assertThat(notifier.attempts).as("ni recuperación ni aviso viejo").isEmpty();

		results.put("retirado", FALLO);
		Vigia returned = new Vigia(2, "web", "retirado");
		returned.pasadas(1);
		assertThat(notifier.attempts).isEmpty();
		returned.pasadas(1);
		assertThat(notifier.delivered).hasSize(1);
		assertThat(notifier.delivered.get(0)).contains("retirado").contains("DOWN").doesNotContain("aviso viejo");
	}

	@Test
	void elPlanificadorIgnoraEstadoGuardadoDeUnCheckNoConfigurado() {
		ManualExecutor executor = new ManualExecutor();
		CheckScheduler scheduler = new CheckScheduler(notifier, new InMemoryStateStore(), executor,
				definition -> () -> OK);

		scheduler.start(List.of(definition("web", 1)),
				Map.of("huerfano", new SavedState(ServiceStatus.DOWN, "aviso viejo")));
		executor.tasks.forEach(Runnable::run);

		assertThat(executor.tasks).hasSize(1);
		assertThat(notifier.attempts).isEmpty();
	}
}
