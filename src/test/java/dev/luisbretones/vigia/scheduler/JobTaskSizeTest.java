package dev.luisbretones.vigia.scheduler;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataAccessResourceFailureException;

import dev.luisbretones.vigia.job.JobDefinition;
import dev.luisbretones.vigia.job.JobSchedule;
import dev.luisbretones.vigia.job.RunOutcome;
import dev.luisbretones.vigia.job.RunStore;
import dev.luisbretones.vigia.job.SaveResult;
import dev.luisbretones.vigia.job.SizeLimit;
import dev.luisbretones.vigia.persistence.JdbcRunStore;
import dev.luisbretones.vigia.state.ServiceStatus;
import dev.luisbretones.vigia.support.MutableClock;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Copias más pequeñas de lo normal. Una al día a las 02:10, plazo a las 04:00.
 */
class JobTaskSizeTest extends JobTaskFixture {

	private static final JobSchedule SCHEDULE = JobSchedule.parse("0 2 * * *", Duration.ofHours(2));
	private static final JobDefinition HALF = sized(50, null);
	private static final Instant FIRST = at("2027-06-10T02:10:00+02:00");

	private int copies;
	private boolean sizesFail;

	private static JobDefinition sized(int maxDrop, String since) {
		return new JobDefinition(ID, SCHEDULE, null,
				new SizeLimit(maxDrop, since == null ? null : LocalDate.parse(since)));
	}

	private RunStore store(Instant now) {
		return new JdbcRunStore(database.app(), new MutableClock(now, ZoneOffset.UTC));
	}

	private RunStore breakable() {
		RunStore real = runStore();
		return new RunStore() {
			@Override
			public SaveResult save(String jobId, UUID runId, RunOutcome outcome, Instant finishedAt) {
				throw new AssertionError();
			}

			@Override
			public Optional<Instant> lastSuccess(String jobId) {
				return real.lastSuccess(jobId);
			}

			@Override
			public Optional<Instant> lastFailure(String jobId) {
				return real.lastFailure(jobId);
			}

			@Override
			public int discardFutureSuccesses(String jobId, Instant now) {
				return real.discardFutureSuccesses(jobId, now);
			}

			@Override
			public int discardFutureFailures(String jobId, Instant now) {
				return real.discardFutureFailures(jobId, now);
			}

			@Override
			public Optional<Instant> openStart(String jobId, Instant since, Instant now) {
				return real.openStart(jobId, since, now);
			}

			@Override
			public List<Long> sizes(String jobId, Instant since, Instant until) {
				if (sizesFail) {
					throw new DataAccessResourceFailureException("clave-secreta");
				}
				return real.sizes(jobId, since, until);
			}
		};
	}

	private JobTask watching(JobDefinition job) {
		JobTask task = arranque(job, breakable(), stateStore(), notifier);
		task.run();
		return task;
	}

	/** La copia del día siguiente, con la pasada de un minuto después. */
	private void copy(JobTask task, Long bytes) {
		Instant at = FIRST.plus(Duration.ofDays(copies++));
		store(at).save(ID, new UUID(7, copies), RunOutcome.SUCCESS, at, bytes);
		go(at.plusSeconds(60));
		task.run();
	}

	private void copies(JobTask task, long... sizes) {
		for (long size : sizes) {
			copy(task, size);
		}
	}

	private String kinds() {
		return notifier.delivered.stream().map(alert -> alert.startsWith("🔴") ? "R" : "V")
				.collect(Collectors.joining());
	}

	// --- cuándo salta ---

	@Test
	void unaCopiaMenorQueLaMitadDaUnSoloRojoConLosTresTamanosYLaSiguienteBuenaElVerde() {
		JobTask task = watching(HALF);
		copies(task, 90_000_000, 110_000_000, 100_000_000, 105_000_000, 95_000_000);
		assertThat(notifier.attempts).isEmpty();

		copy(task, 12_345_678L);
		task.run();

		assertThat(notifier.attempts).containsExactly("🔴 " + ID + ": la última copia ocupa demasiado poco."
				+ " Recibido: 12,3 MB (12345678 bytes). Referencia: 100,0 MB (100000000 bytes)."
				+ " Mínimo aceptado: 50,0 MB (50000000 bytes)." + " Si el cambio es bueno, pon size_since en el YAML.");
		assertThat(row().status()).isEqualTo(ServiceStatus.DOWN);

		copy(task, 99_000_000L);
		assertThat(kinds()).isEqualTo("RV");
	}

	@Test
	void justoElMinimoValeYUnByteMenosNo() {
		JobTask task = watching(HALF);
		copies(task, 1001, 1001, 1001, 1001, 1001);

		copy(task, 501L);
		assertThat(kinds()).isEmpty();
		copy(task, 500L);
		assertThat(kinds()).isEqualTo("R");
	}

	@Test
	void conUnaCaidaMaximaDel30PorCientoElMinimoEsEl70() {
		JobTask task = watching(sized(30, null));
		copies(task, 1000, 1000, 1000, 1000, 1000, 700);
		assertThat(kinds()).isEmpty();

		copy(task, 699L);
		assertThat(notifier.attempts).singleElement().asString().contains("(700 bytes)", "(699 bytes)");
	}

	@Test
	void conCuatroCopiasAnterioresAunNoSeComparaYConCincoSi() {
		JobTask task = watching(HALF);
		copies(task, 1000, 1000, 1000, 1000, 1);
		assertThat(kinds()).isEmpty();

		copy(task, 1L);
		assertThat(kinds()).isEqualTo("R");
	}

	@Test
	void sinAnomalyElTamanoNoAlerta() {
		JobTask task = watching(DUMP);
		copies(task, 1000, 1000, 1000, 1000, 1000, 1);

		assertThat(notifier.attempts).isEmpty();
	}

	// al activar anomaly, las copias anteriores pueden no llevar tamaño
	@Test
	void lasCopiasSinTamanoNiCuentanNiSeJuzgan() {
		JobTask task = watching(HALF);
		for (int i = 0; i < 6; i++) {
			copy(task, null);
		}
		copies(task, 1000, 1000, 1000, 1000, 1000);
		copy(task, null);
		assertThat(kinds()).isEmpty();

		copy(task, 400L);
		assertThat(kinds()).isEqualTo("R");
	}

	// --- la referencia no baja sola ---

	@Test
	void veinteCopiasCortadasSeguidasNoSeDanPorNormales() {
		JobTask task = watching(HALF);
		copies(task, 1000, 1000, 1000, 1000, 1000);
		for (int i = 0; i < 20; i++) {
			copy(task, 100L);
		}
		assertThat(kinds()).isEqualTo("R");

		copy(task, 1000L);
		assertThat(kinds()).isEqualTo("RV");
	}

	@Test
	void unaBajadaLentaAcabaSaltando() {
		JobTask task = watching(HALF);
		copies(task, 100_000, 100_000, 100_000, 100_000, 100_000);
		double size = 100_000;
		int days = 0;
		while (notifier.attempts.isEmpty() && days < 60) {
			size *= 0.98;
			days++;
			copy(task, (long) size);
		}

		// 0,98 elevado a 35 es el primero menor que 0,5
		assertThat(days).isEqualTo(35);
	}

	@Test
	void crecerNoAlertaNiAlVolverDeUnPicoAislado() {
		JobTask task = watching(HALF);
		copies(task, 1000, 1000, 1000, 1000, 1000, 9000, 1000, 9000, 1000, 1000, 1000, 1000);

		assertThat(notifier.attempts).isEmpty();
	}

	// el límite conocido, y su salida sin tocar la base
	@Test
	void unPicoDeTresCopiasSubeLaReferenciaYSizeSinceLaReinicia() {
		JobTask task = watching(HALF);
		copies(task, 1000, 1000, 1000, 1000, 1000, 9000, 9000, 9000, 1000);
		assertThat(kinds()).isEqualTo("R");
		assertThat(notifier.attempts.getFirst()).contains("Referencia: 9,0 kB (9000 bytes)");

		// el 10 de junio fue la primera, así que la última es del 18
		JobTask after = watching(sized(50, "2027-06-18"));
		assertThat(kinds()).as("falta una copia nueva").isEqualTo("R");
		copy(after, 1000L);
		assertThat(kinds()).isEqualTo("RV");

		copies(after, 1000, 1000, 1000, 400);
		assertThat(kinds()).isEqualTo("RVR");
	}

	// la segunda llegó después del 🔴 y con size_since ya es buena: no hay que
	// esperar
	@Test
	void conDosCopiasDelTamanoNuevoSizeSinceRecuperaAlArrancar() {
		JobTask task = watching(HALF);
		copies(task, 1000, 1000, 1000, 1000, 1000, 400, 400);
		assertThat(kinds()).isEqualTo("R");

		watching(sized(50, "2027-06-15"));
		assertThat(kinds()).isEqualTo("RV");
	}

	@Test
	void sizeSinceEmpiezaALas00DeMadrid() {
		store(at("2027-06-09T23:59:59+02:00")).save(ID, new UUID(8, 1), RunOutcome.SUCCESS, null, 1L);
		store(at("2027-06-10T00:00:00+02:00")).save(ID, new UUID(8, 2), RunOutcome.SUCCESS, null, 2L);

		assertThat(runStore().sizes(ID, new SizeLimit(50, LocalDate.parse("2027-06-10")).from(), FIRST))
				.containsExactly(2L);
	}

	@Test
	void unExitoDescartadoNoCuentaParaLaReferencia() {
		JobTask task = watching(HALF);
		copies(task, 1000, 1000, 1000, 1000, 1000);
		for (int i = 1; i <= 5; i++) {
			store(at("2028-01-0" + i + "T00:00:00Z")).save(ID, new UUID(9, i), RunOutcome.SUCCESS, null, 9000L);
		}
		copies(task, 1000);

		assertThat(notifier.attempts).isEmpty();
	}

	// --- un solo incidente ---

	@Test
	void tamanoFalloYPlazoVencidoSonElMismoIncidente() {
		JobTask task = watching(HALF);
		copies(task, 1000, 1000, 1000, 1000, 1000, 1);
		Instant failed = clock.instant().plusSeconds(3600);
		store(failed).save(ID, new UUID(6, 1), RunOutcome.FAIL);
		go(failed.plusSeconds(60));
		task.run();
		go(failed.plus(Duration.ofDays(2)));
		task.run();

		assertThat(kinds()).isEqualTo("R");
	}

	@Test
	void unaCopiaPequenaNoRecuperaUnFallo() {
		JobTask task = watching(HALF);
		copies(task, 1000, 1000, 1000, 1000, 1000);
		failAt("2027-06-14T20:00:00+02:00");
		pasadaEn(task, "2027-06-14T20:01:00+02:00");
		copies(task, 1);
		assertThat(kinds()).isEqualTo("R");

		copies(task, 1000);
		assertThat(kinds()).isEqualTo("RV");
	}

	@Test
	void reiniciarNiRepiteNiPierdeElRojo() {
		JobTask task = watching(HALF);
		copies(task, 1000, 1000, 1000, 1000, 1000, 1);
		watching(HALF);
		assertThat(kinds()).isEqualTo("R");

		// la siguiente llega con Vigía parada
		copies++;
		Instant at = FIRST.plus(Duration.ofDays(6));
		store(at).save(ID, new UUID(7, 99), RunOutcome.SUCCESS, at, 1000L);
		go(at.plusSeconds(60));
		watching(HALF);
		assertThat(kinds()).isEqualTo("RV");
	}

	@Test
	void unaCopiaPequenaRecibidaConVigiaParadaAvisaAlArrancar() {
		JobTask task = watching(HALF);
		copies(task, 1000, 1000, 1000, 1000, 1000);
		Instant at = FIRST.plus(Duration.ofDays(5));
		store(at).save(ID, new UUID(7, 99), RunOutcome.SUCCESS, at, 1L);
		go(at.plusSeconds(60));

		watching(HALF);

		assertThat(kinds()).isEqualTo("R");
	}

	// --- si no se pueden leer los tamaños ---

	@Test
	void sinPoderLeerLosTamanosElVerdeEsperaYElTrabajoCuentaComoNoLeido() {
		JobTask task = watching(HALF);
		copies(task, 1000, 1000, 1000, 1000, 1000, 1);
		sizesFail = true;
		copies(task, 1);
		assertThat(kinds()).isEqualTo("R");
		assertThat(task.lastReadSucceeded()).isFalse();

		sizesFail = false;
		task.run();
		assertThat(kinds()).as("era otra copia pequeña").isEqualTo("R");
		assertThat(task.lastReadSucceeded()).isTrue();
	}

	@ParameterizedTest
	@ValueSource(booleans = {true, false})
	void sinPoderLeerLosTamanosLosDemasRojosSalen(boolean fail) {
		JobTask task = watching(HALF);
		copies(task, 1000);
		sizesFail = true;
		if (fail) {
			failAt("2027-06-10T20:00:00+02:00");
			pasadaEn(task, "2027-06-10T20:01:00+02:00");
		} else {
			pasadaEn(task, "2027-06-11T04:00:00+02:00");
		}

		assertThat(kinds()).isEqualTo("R");
		assertThat(notifier.attempts.getFirst()).doesNotContain("ocupa");
	}

	@Test
	void sinPoderLeerLosTamanosElAtascoTambienSale() {
		JobTask task = watching(new JobDefinition(ID, SCHEDULE, Duration.ofHours(1), new SizeLimit(50, null)));
		copies(task, 1000);
		sizesFail = true;
		store(at("2027-06-10T20:00:00+02:00")).saveStart(ID, new UUID(5, 1));
		pasadaEn(task, "2027-06-10T21:00:00+02:00");

		assertThat(notifier.attempts).singleElement().asString().contains("no ha terminado a tiempo");
	}

	// descartado por llegar fuera de orden, con la hora de llegada normal
	@Test
	void losTamanosDejanFueraLoDescartadoYLoQueLlegaDespues() {
		RunStore runs = store(FIRST);
		runs.save(ID, new UUID(4, 1), RunOutcome.SUCCESS, FIRST.minusSeconds(60), 1L);
		runs.save(ID, new UUID(4, 2), RunOutcome.FAIL, FIRST.minusSeconds(20));
		runs.save(ID, new UUID(4, 3), RunOutcome.SUCCESS, FIRST.minusSeconds(40), 2L);
		store(FIRST.plusSeconds(1)).save(ID, new UUID(4, 4), RunOutcome.SUCCESS, FIRST, 3L);

		assertThat(runs.sizes(ID, Instant.EPOCH, FIRST)).containsExactly(1L);
		assertThat(runs.sizes(ID, Instant.EPOCH, FIRST.plusSeconds(1))).containsExactly(1L, 3L);
	}
}
