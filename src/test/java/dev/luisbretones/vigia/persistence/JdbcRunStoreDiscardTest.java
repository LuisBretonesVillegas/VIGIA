package dev.luisbretones.vigia.persistence;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import dev.luisbretones.vigia.job.RunOutcome;
import dev.luisbretones.vigia.job.SaveResult;
import dev.luisbretones.vigia.support.MutableClock;
import dev.luisbretones.vigia.support.TestPostgres;

import static org.assertj.core.api.Assertions.assertThat;

class JdbcRunStoreDiscardTest {

	private static final Instant AHORA = Instant.parse("2001-06-10T00:20:00.123Z");
	private static final Instant LIMITE = AHORA.plus(Duration.ofMinutes(5));
	private static final Instant PASADO = AHORA.minus(Duration.ofDays(1));
	private static final Instant FUTURO = AHORA.plus(Duration.ofDays(30));
	private static final UUID RUN = new UUID(0, 1);

	private TestPostgres database;
	private JdbcRunStore store;

	@BeforeEach
	void crearStore() {
		database = TestPostgres.migratedDatabase();
		store = storeAt(AHORA);
	}

	private JdbcRunStore storeAt(Instant instant) {
		return new JdbcRunStore(database.app(), new MutableClock(instant, ZoneId.of("Europe/Madrid")));
	}

	/** Descartes guardados, como "trabajo/run". */
	private List<String> discarded() {
		return new JdbcTemplate(database.owner())
				.queryForList("SELECT job_id || '/' || run_id FROM job_run_discarded ORDER BY 1", String.class);
	}

	@Test
	void cincoMinutosExactosNoSeDescarta() {
		storeAt(LIMITE).save("dump", RUN, RunOutcome.SUCCESS);

		assertThat(store.discardFutureSuccesses("dump", AHORA)).isZero();

		assertThat(store.lastSuccess("dump")).contains(LIMITE);
		assertThat(discarded()).isEmpty();
	}

	@Test
	void unMicrosegundoMasSeDescarta() {
		storeAt(LIMITE.plusNanos(1000)).save("dump", RUN, RunOutcome.SUCCESS);

		assertThat(store.discardFutureSuccesses("dump", AHORA)).isEqualTo(1);

		assertThat(store.lastSuccess("dump")).isEmpty();
		assertThat(discarded()).containsExactly("dump/" + RUN);
	}

	@Test
	void soloSeDescartanLosFuturosDeEseTrabajo() {
		storeAt(PASADO).save("dump", new UUID(0, 9), RunOutcome.SUCCESS);
		storeAt(FUTURO).save("dump", RUN, RunOutcome.SUCCESS);
		storeAt(FUTURO.plusSeconds(1)).save("dump", new UUID(0, 2), RunOutcome.SUCCESS);
		// mismo run_id en otro trabajo
		storeAt(FUTURO).save("vzdump", RUN, RunOutcome.SUCCESS);

		assertThat(store.discardFutureSuccesses("dump", AHORA)).isEqualTo(2);

		assertThat(store.lastSuccess("dump")).contains(PASADO);
		assertThat(store.lastSuccess("vzdump")).contains(FUTURO);
		assertThat(discarded()).containsExactly("dump/" + RUN, "dump/" + new UUID(0, 2));
	}

	@Test
	void repetirElDescarteNoCuentaDosVecesYSoloCuentaLosNuevos() {
		storeAt(FUTURO).save("dump", RUN, RunOutcome.SUCCESS);
		assertThat(store.discardFutureSuccesses("dump", AHORA)).isEqualTo(1);

		assertThat(store.discardFutureSuccesses("dump", AHORA)).isZero();
		storeAt(FUTURO).save("dump", new UUID(0, 2), RunOutcome.SUCCESS);
		assertThat(store.discardFutureSuccesses("dump", AHORA)).isEqualTo(1);

		assertThat(discarded()).hasSize(2);
	}

	@Test
	void loDescartadoSigueDescartadoAlLlegarSuFechaYTrasReiniciarOReenviarse() {
		storeAt(FUTURO).save("dump", RUN, RunOutcome.SUCCESS);
		store.discardFutureSuccesses("dump", AHORA);
		JdbcRunStore later = storeAt(FUTURO.plus(Duration.ofDays(1)));

		assertThat(later.save("dump", RUN, RunOutcome.SUCCESS)).isEqualTo(SaveResult.REPEATED_SAME);
		assertThat(later.discardFutureSuccesses("dump", FUTURO.plus(Duration.ofDays(1)))).isZero();
		assertThat(later.lastSuccess("dump")).isEmpty();

		// la ejecución recibida no se borra ni se cambia
		assertThat(new JdbcTemplate(database.owner()).queryForObject("SELECT count(*) FROM job_run", Integer.class))
				.isEqualTo(1);
	}

	@Test
	void unFailFuturoNoSeDescartaNiCuentaComoExito() {
		storeAt(FUTURO).save("dump", RUN, RunOutcome.FAIL);

		assertThat(store.discardFutureSuccesses("dump", AHORA)).isZero();

		assertThat(store.lastSuccess("dump")).isEmpty();
		assertThat(discarded()).isEmpty();
	}

	@Test
	void unTrabajoSinEjecucionesNoDescartaNada() {
		assertThat(store.discardFutureSuccesses("x'; DROP TABLE job_run; --", AHORA)).isZero();
	}
}
