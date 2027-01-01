package dev.luisbretones.vigia.scheduler;

import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.DataAccessResourceFailureException;

import dev.luisbretones.vigia.job.JobState;
import dev.luisbretones.vigia.state.ServiceStatus;

import static org.assertj.core.api.Assertions.assertThat;

@ExtendWith(OutputCaptureExtension.class)
class JobRoundTest extends JobRoundFixture {

	private static final String SECRET = "jdbc:postgresql://db/vigia?password=clave-secreta";
	private static final Duration LIMIT = Duration.ofMinutes(15);
	private static final Duration LATE = LIMIT.plusNanos(1);
	private static final Duration MINUTE = Duration.ofMinutes(1);

	@AfterEach
	void quitarInterrupcion() {
		Thread.interrupted();
	}

	private static void databaseDown() {
		throw new DataAccessResourceFailureException(SECRET, new SQLException(SECRET, "08006"));
	}

	private void breakReads(String... ids) {
		for (String id : ids) {
			reads.put(id, JobRoundTest::databaseDown);
		}
	}

	private List<String> warnings() {
		return notifier.delivered.stream().filter(m -> m.contains("sin poder comprobar")).toList();
	}

	@Test
	void laLecturaSoloCuentaComoHechaSiLaUltimaPasadaDevolvio() {
		JobTask task = task("a");

		assertThat(task.lastReadSucceeded()).isFalse();
		task.run();
		assertThat(task.lastReadSucceeded()).isTrue();
		breakReads("a");
		task.run();
		assertThat(task.lastReadSucceeded()).isFalse();
		reads.put("a", () -> {
			throw new AssertionError("Error en la lectura");
		});
		task.run();
		assertThat(task.lastReadSucceeded()).isFalse();
		reads.clear();
		task.run();
		assertThat(task.lastReadSucceeded()).isTrue();
	}

	@ParameterizedTest
	// el último da la vuelta de Long.MAX_VALUE a Long.MIN_VALUE antes de cumplirse
	@ValueSource(longs = {0, -5_000_000_000_000_000L, Long.MIN_VALUE, Long.MAX_VALUE - 60_000_000_000L})
	void quinceMinutosJustosNoAvisanYUnInstanteMasSi(long start) {
		nanos.set(start);
		breakReads("a");
		JobRound round = round("a");

		round.run();
		pass(round, LIMIT);
		assertThat(notifier.attempts).isEmpty();
		pass(round, Duration.ofNanos(1));

		assertThat(notifier.delivered).singleElement().asString()
				.contains("⚠️", "15 minutos", "sin poder comprobar", "a").doesNotContain("\n", "en total");
	}

	@Test
	void elPlazoCuentaDesdeLaUltimaLecturaBuena() {
		JobRound round = round("a");
		pass(round, Duration.ofHours(3));
		breakReads("a");

		pass(round, LIMIT);
		assertThat(notifier.attempts).isEmpty();
		pass(round, Duration.ofNanos(1));

		assertThat(warnings()).hasSize(1);
	}

	@Test
	void unTrabajoNuncaLeidoCuentaDesdeQueSeCreoLaPasadaNoDesdeLaPrimera() {
		breakReads("a");
		JobRound round = round("a");

		pass(round, LATE);

		assertThat(warnings()).hasSize(1);
	}

	@ParameterizedTest
	@ValueSource(longs = {1, -1})
	void unSaltoDelRelojDelSistemaNoAvisaNiRetrasaElAviso(long days) {
		JobRound round = round("a");
		round.run();
		breakReads("a");
		clock.advance(Duration.ofDays(days));

		pass(round, MINUTE);
		assertThat(notifier.attempts).isEmpty();
		clock.advance(Duration.ofDays(days));
		pass(round, LIMIT);

		assertThat(warnings()).hasSize(1);
	}

	@ParameterizedTest
	@ValueSource(ints = {1, 20, 21, 200})
	void unaCaidaTotalDaUnSoloAvisoConElTotalYCabeEnTelegram(int jobs, CapturedOutput output) {
		List<String> ids = IntStream.range(0, jobs).mapToObj(i -> "t-%03d-".formatted(i) + "x".repeat(57)).toList();
		breakReads(ids.toArray(String[]::new));
		JobRound round = round(ids);

		for (int minute = 0; minute < 40; minute++) {
			pass(round, MINUTE);
		}

		assertThat(notifier.attempts).hasSize(1);
		String warning = notifier.delivered.getFirst();
		assertThat(warning).contains("15 minutos", "sin poder comprobar").doesNotContain("\n", "en total", SECRET)
				.hasSizeLessThan(4000);
		assertThat(warning.replaceAll("t-\\d{3}-x+", "")).containsPattern("\\b" + jobs + "\\b");
		assertThat(warning).contains(ids.subList(0, Math.min(jobs, 20)));
		if (jobs > 20) {
			assertThat(warning).contains("y " + (jobs - 20) + " más").doesNotContain(ids.get(20));
		}
		assertThat(output.getAll()).doesNotContain("clave-secreta");
	}

	@Test
	void siSoloFallaUnoLosDemasSiguenAvisandoSusCaidas() {
		breakReads("roto");
		JobRound round = round("roto", "sano", "vencido");
		overdue.put("vencido", true);

		round.run();
		assertThat(notifier.delivered).singleElement().asString().startsWith("🔴 vencido");
		pass(round, LATE);
		overdue.put("sano", true);
		pass(round, MINUTE);

		assertThat(notifier.delivered).hasSize(3);
		assertThat(warnings()).singleElement().asString().contains("roto").doesNotContain("sano", "vencido");
		assertThat(notifier.delivered.get(2)).startsWith("🔴 sano");
	}

	@Test
	void unoQueSeSumaMasTardeSeAvisaSoloConElTotal() {
		breakReads("alfa");
		JobRound round = round("alfa", "beta");
		pass(round, Duration.ofMinutes(10));
		breakReads("beta");
		pass(round, Duration.ofMinutes(6));
		assertThat(warnings()).hasSize(1);

		pass(round, Duration.ofMinutes(10));

		assertThat(warnings()).hasSize(2);
		assertThat(warnings().get(1)).contains("beta", "2 en total").doesNotContain("alfa", "\n");
	}

	@Test
	void unaRecuperacionParcialCallaYLaTotalDaUnSoloVerde() {
		breakReads("a", "b");
		JobRound round = round("a", "b");
		pass(round, LATE);

		reads.remove("a");
		pass(round, MINUTE);
		assertThat(notifier.attempts).hasSize(1);
		reads.remove("b");
		pass(round, MINUTE);
		pass(round, MINUTE);
		pass(round, Duration.ofHours(1));

		assertThat(notifier.attempts).hasSize(2);
		assertThat(notifier.delivered.get(1)).contains("🟢", "vuelve a comprobar").doesNotContain("\n");
	}

	@Test
	void unoRecuperadoQueRecaeConOtrosAtrasadosVuelveAContar() {
		breakReads("alfa", "beta");
		JobRound round = round("alfa", "beta");
		pass(round, LATE);
		reads.remove("beta");
		pass(round, MINUTE);

		breakReads("beta");
		pass(round, LATE);

		assertThat(warnings()).hasSize(2);
		assertThat(warnings().get(1)).contains("beta", "2 en total").doesNotContain("alfa");
		assertThat(notifier.delivered).hasSize(2);
	}

	@Test
	void recaerOtrosQuinceMinutosVuelveAAvisar() {
		breakReads("a");
		JobRound round = round("a");
		pass(round, LATE);
		reads.clear();
		pass(round, MINUTE);
		breakReads("a");

		pass(round, LIMIT);
		assertThat(notifier.attempts).hasSize(2);
		pass(round, Duration.ofNanos(1));

		assertThat(warnings()).hasSize(2);
		assertThat(warnings().get(1)).doesNotContain("en total");
	}

	@Test
	void parpadeosDeMenosDeQuinceMinutosNoAvisanNunca() {
		JobRound round = round("a", "b");

		for (int cycle = 0; cycle < 20; cycle++) {
			breakReads("a", "b");
			for (int minute = 0; minute < 14; minute++) {
				pass(round, MINUTE);
			}
			reads.clear();
			pass(round, MINUTE);
		}

		assertThat(notifier.attempts).isEmpty();
	}

	@Test
	void conTelegramCaidoSeReintentaSinDuplicar() {
		breakReads("a");
		JobRound round = round("a");
		notifier.failing = true;
		pass(round, LATE);
		pass(round, MINUTE);
		assertThat(notifier.delivered).isEmpty();

		notifier.failing = false;
		pass(round, MINUTE);
		pass(round, MINUTE);

		assertThat(notifier.delivered).singleElement().asString().contains("sin poder comprobar").doesNotContain("\n",
				"fallo interno");
	}

	@Test
	void siSeRecuperaConTelegramCaidoSalenElAvisoYElVerdeEnOrden() {
		breakReads("a");
		JobRound round = round("a");
		notifier.failing = true;
		pass(round, LATE);
		reads.clear();
		pass(round, MINUTE);

		notifier.failing = false;
		pass(round, MINUTE);
		pass(round, MINUTE);

		String sent = String.join("\n", notifier.delivered);
		assertThat(sent.lines()).hasSize(2);
		assertThat(sent.lines().toList().get(0)).contains("⚠️", "sin poder comprobar");
		assertThat(sent.lines().toList().get(1)).contains("🟢", "vuelve a comprobar");
	}

	@ParameterizedTest
	@ValueSource(booleans = {true, false})
	void unFalloInesperadoEnUnaLecturaNoImpideLasSiguientesYCuentaComoNoLeido(boolean error) {
		reads.put("a", () -> {
			if (error) {
				throw new StackOverflowError(SECRET);
			}
			throw new IllegalStateException(SECRET);
		});
		overdue.put("b", true);
		JobRound round = round("a", "b");

		round.run();
		assertThat(readCount).containsEntry("b", 1);
		assertThat(notifier.delivered).anyMatch(m -> m.startsWith("🔴 b"));
		pass(round, LATE);

		assertThat(warnings()).singleElement().asString().contains("a").doesNotContain("b,", ", b");
		assertThat(notifier.attempts).noneMatch(m -> m.contains("clave-secreta"));
	}

	@Test
	void unaLecturaBuenaCuentaAunqueNoSePuedaGuardarElEstado() {
		overdue.put("a", true);
		JobRound round = new JobRound(Map.of("a", new JobTask(job("a"), check(),
				new JobState(ServiceStatus.UP, null, null), notifier, new BrokenStore())), notifier, nanos::get);

		pass(round, MINUTE);
		pass(round, LATE);

		assertThat(notifier.delivered).singleElement().asString().startsWith("🔴 a");
		assertThat(readCount).containsEntry("a", 2);
	}

	private static final class BrokenStore implements dev.luisbretones.vigia.job.JobStateStore {
		@Override
		public Map<String, JobState> loadAll() {
			return Map.of();
		}

		@Override
		public void save(String jobId, JobState state) {
			databaseDown();
		}
	}

	@Test
	void conElHiloInterrumpidoCortaLaPasadaSinDecidirNada() {
		reads.put("a", () -> Thread.currentThread().interrupt());
		breakReads("b", "c");
		JobRound round = round("a", "b", "c");

		pass(round, LATE);

		assertThat(readCount).containsOnlyKeys("a");
		assertThat(Thread.interrupted()).as("la interrupción se conserva").isTrue();
		reads.clear();
		pass(round, MINUTE);
		// si la pasada cortada hubiera decidido algo, saldría ahora
		assertThat(readCount).containsEntry("b", 1).containsEntry("c", 1);
		assertThat(notifier.attempts).isEmpty();
	}

	@Test
	void interrumpidaEnElUltimoTrabajoTampocoDecide() {
		breakReads("a");
		reads.put("b", () -> Thread.currentThread().interrupt());
		JobRound round = round("a", "b");

		pass(round, LATE);
		Thread.interrupted();
		reads.clear();
		pass(round, MINUTE);

		assertThat(notifier.attempts).isEmpty();
	}

	@Test
	void lasLecturasLentasNoRepartenLasMarcasTodosVencenALaVez() {
		for (String id : List.of("a", "b", "c")) {
			reads.put(id, () -> elapse(Duration.ofMinutes(5)));
		}
		JobRound round = round("a", "b", "c");
		round.run();
		breakReads("a", "b", "c");

		pass(round, LIMIT);
		assertThat(notifier.attempts).isEmpty();
		pass(round, Duration.ofNanos(1));

		assertThat(warnings()).singleElement().asString().contains("a, b, c");
	}

	@Test
	void cadaPasadaTomaUnaSolaMarcaDeTiempo() {
		breakReads("a", "b", "c");
		Map<String, JobTask> tasks = new java.util.TreeMap<>(Map.of("a", task("a"), "b", task("b"), "c", task("c")));
		// cada consulta del tiempo lo adelanta 10 minutos
		JobRound round = new JobRound(tasks, notifier, () -> nanos.getAndAdd(Duration.ofMinutes(10).toNanos()));

		round.run();
		assertThat(notifier.attempts).isEmpty();
		round.run();

		assertThat(warnings()).singleElement().asString().contains("a, b, c");
	}
}
