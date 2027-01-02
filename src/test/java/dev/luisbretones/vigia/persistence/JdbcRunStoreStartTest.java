package dev.luisbretones.vigia.persistence;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

import dev.luisbretones.vigia.job.RunOutcome;
import dev.luisbretones.vigia.support.TestPostgres;

import static dev.luisbretones.vigia.job.RunOutcome.FAIL;
import static dev.luisbretones.vigia.job.RunOutcome.SUCCESS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

/** Qué ejecución sigue abierta. Las horas son segundos desde NOW. */
class JdbcRunStoreStartTest {

	private static final Instant NOW = Instant.parse("2027-06-10T00:20:00Z");
	private static final UUID A = new UUID(0, 1);
	private static final UUID B = new UUID(0, 2);

	private TestPostgres database;

	@BeforeEach
	void crearBase() {
		database = TestPostgres.migratedDatabase();
	}

	private JdbcRunStore at(long seconds) {
		return new JdbcRunStore(database.app(), Clock.fixed(NOW.plusSeconds(seconds), ZoneOffset.UTC));
	}

	private Optional<Instant> open(long now) {
		return at(now).openStart("dump", NOW, NOW.plusSeconds(now));
	}

	private static Optional<Instant> since(long seconds) {
		return Optional.of(NOW.plusSeconds(seconds));
	}

	@Test
	void sinIniciosNoHayNadaAbierto() {
		at(5).save("dump", A, SUCCESS);

		assertThat(open(10)).isEmpty();
	}

	@Test
	void repetirElInicioConservaLaPrimeraHora() {
		at(10).saveStart("dump", A);
		at(500).saveStart("dump", A);

		assertThat(open(600)).isEqualTo(since(10));
	}

	@ParameterizedTest
	@EnumSource(RunOutcome.class)
	void suFinalLaCierraLlegueAntesODespues(RunOutcome outcome) {
		at(10).saveStart("dump", A);
		at(20).save("dump", A, outcome);
		assertThat(open(30)).isEmpty();

		at(40).save("dump", B, outcome);
		at(50).saveStart("dump", B);
		assertThat(open(60)).isEmpty();
	}

	@Test
	void deDosIniciosMandaElUltimo() {
		at(10).saveStart("dump", A);
		at(20).saveStart("dump", B);
		assertThat(open(30)).isEqualTo(since(20));

		at(40).save("dump", B, FAIL);
		assertThat(open(50)).as("el primero no vuelve a abrirse").isEmpty();
	}

	@Test
	void unExitoPosteriorDeOtraEjecucionLaCierraYUnFalloOUnoAnteriorNo() {
		at(5).save("dump", new UUID(0, 3), SUCCESS);
		at(10).saveStart("dump", A);
		at(20).save("dump", B, FAIL);
		assertThat(open(30)).isEqualTo(since(10));

		at(40).save("dump", new UUID(0, 4), SUCCESS);
		assertThat(open(50)).isEmpty();
	}

	@Test
	void unExitoDescartadoNoLaCierra() {
		at(10).saveStart("dump", A);
		at(20).save("dump", new UUID(0, 3), FAIL, NOW.plusSeconds(20));
		// terminó antes que el fallo: se guarda sin que cuente
		at(30).save("dump", new UUID(0, 4), SUCCESS, NOW.plusSeconds(1));

		assertThat(open(40)).isEqualTo(since(10));
	}

	@ParameterizedTest
	@CsvSource({"-10,false", "0,false", "1,true", "400,true", "401,false"})
	void soloCuentaDespuesDelInicioDeVigilanciaYHasta5MinutosEnElFuturo(long start, boolean counts) {
		at(start).saveStart("dump", A);

		assertThat(open(100).isPresent()).isEqualTo(counts);
	}

	@Test
	void unInicioFuturoNoTapaAlBueno() {
		at(10).saveStart("dump", A);
		at(90_000).saveStart("dump", B);

		assertThat(open(20)).isEqualTo(since(10));
	}

	@Test
	void losTrabajosNoSeMezclan() {
		at(10).saveStart("otro", A);
		assertThat(open(20)).isEmpty();

		at(30).saveStart("dump", A);
		at(40).save("otro", A, SUCCESS);
		assertThat(open(50)).isEqualTo(since(30));
	}

	@Test
	void sinTrabajoOSinEjecucionNoSeGuarda() {
		assertThatIllegalArgumentException().isThrownBy(() -> at(0).saveStart(null, A));
		assertThatIllegalArgumentException().isThrownBy(() -> at(0).saveStart("", A));
		assertThatIllegalArgumentException().isThrownBy(() -> at(0).saveStart("dump", null));
	}
}
