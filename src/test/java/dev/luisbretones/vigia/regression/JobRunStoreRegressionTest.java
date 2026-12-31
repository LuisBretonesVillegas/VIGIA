package dev.luisbretones.vigia.regression;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import dev.luisbretones.vigia.job.JobSchedule;
import dev.luisbretones.vigia.job.RunOutcome;
import dev.luisbretones.vigia.job.SaveResult;
import dev.luisbretones.vigia.persistence.JdbcRunStore;
import dev.luisbretones.vigia.support.MutableClock;
import dev.luisbretones.vigia.support.TestPostgres;

import static org.assertj.core.api.Assertions.assertThat;

class JobRunStoreRegressionTest {

	private static final UUID RUN = new UUID(0, 1);

	private static JdbcRunStore storeAt(Instant now) {
		return new JdbcRunStore(TestPostgres.migratedDatabase().app(), new MutableClock(now, ZoneOffset.UTC));
	}

	/**
	 * PostgreSQL redondea a microsegundos: un éxito justo antes de la hora prevista
	 * se guardaba en la hora exacta y el plazo se saltaba esa ejecución.
	 */
	@Test
	void laHoraGuardadaNoSeRedondeaHaciaDelante() {
		Instant justBefore = Instant.parse("2027-06-09T23:59:59.999999600Z");
		JdbcRunStore store = storeAt(justBefore);
		store.save("dump", RUN, RunOutcome.SUCCESS);

		JobSchedule schedule = JobSchedule.parse("0 2 * * *", Duration.ZERO);
		assertThat(schedule.deadlineAfter(store.lastSuccess("dump").orElseThrow()))
				.isEqualTo(schedule.deadlineAfter(justBefore)).isEqualTo(Instant.parse("2027-06-10T00:00:00Z"));
	}

	/** Cada repetido se compara con lo guardado de su propio trabajo. */
	@Test
	void unRepetidoSeComparaConSuTrabajoAunqueOtroCompartaElRunId() {
		JdbcRunStore store = storeAt(Instant.parse("2027-06-10T00:20:00Z"));
		store.save("a", RUN, RunOutcome.SUCCESS);
		store.save("b", RUN, RunOutcome.FAIL);

		assertThat(store.save("a", RUN, RunOutcome.SUCCESS)).isEqualTo(SaveResult.REPEATED_SAME);
		assertThat(store.save("a", RUN, RunOutcome.FAIL)).isEqualTo(SaveResult.REPEATED_DIFFERENT);
		assertThat(store.save("b", RUN, RunOutcome.FAIL)).isEqualTo(SaveResult.REPEATED_SAME);
		assertThat(store.save("b", RUN, RunOutcome.SUCCESS)).isEqualTo(SaveResult.REPEATED_DIFFERENT);
	}
}
