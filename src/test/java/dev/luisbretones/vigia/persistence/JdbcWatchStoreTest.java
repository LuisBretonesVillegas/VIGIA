package dev.luisbretones.vigia.persistence;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.TimeZone;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import dev.luisbretones.vigia.support.TestPostgres;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

class JdbcWatchStoreTest {

	private static final Instant INICIO = Instant.parse("2001-06-10T00:20:00.123Z");
	private static final Instant DESPUES = INICIO.plus(Duration.ofDays(90));

	private record Row(String jobId, Instant since, boolean retired) {
	}

	private TestPostgres database;
	private JdbcWatchStore store;

	@BeforeEach
	void crearStore() {
		database = TestPostgres.migratedDatabase();
		store = new JdbcWatchStore(database.app());
	}

	/** Lee las filas sin pasar por JdbcWatchStore. */
	private List<Row> rows() {
		return new JdbcTemplate(database.owner()).query(
				"SELECT job_id, watched_since, retired FROM job_watch ORDER BY job_id COLLATE \"C\"",
				(rs, n) -> new Row(rs.getString(1), rs.getObject(2, OffsetDateTime.class).toInstant(),
						rs.getBoolean(3)));
	}

	@Test
	void laPrimeraVezGuardaLaHoraDadaYDespuesNoLaMueve() {
		assertThat(store.watchedSince("dump", INICIO)).isEqualTo(INICIO);
		assertThat(store.watchedSince("dump", INICIO)).isEqualTo(INICIO);
		assertThat(store.watchedSince("dump", DESPUES)).isEqualTo(INICIO);
		assertThat(new JdbcWatchStore(database.app()).watchedSince("dump", DESPUES)).isEqualTo(INICIO);

		assertThat(rows()).containsExactly(new Row("dump", INICIO, false));
	}

	@Test
	void laHoraSeTruncaAMicrosegundos() {
		Instant conNanos = Instant.parse("2001-06-10T00:20:00.999999999Z");
		Instant truncada = Instant.parse("2001-06-10T00:20:00.999999Z");

		assertThat(store.watchedSince("dump", conNanos)).isEqualTo(truncada);

		assertThat(rows()).containsExactly(new Row("dump", truncada, false));
	}

	@Test
	void unInicioPosteriorAAhoraSeCorrigeYQuedaGuardado() {
		store.watchedSince("dump", DESPUES);

		assertThat(store.watchedSince("dump", INICIO)).isEqualTo(INICIO);
		assertThat(rows()).containsExactly(new Row("dump", INICIO, false));
		assertThat(store.watchedSince("dump", DESPUES)).isEqualTo(INICIO);
	}

	@Test
	void unInicioUnMicrosegundoPosteriorTambienSeCorrige() {
		store.watchedSince("dump", INICIO.plusNanos(1000));

		assertThat(store.watchedSince("dump", INICIO)).isEqualTo(INICIO);
		assertThat(rows()).containsExactly(new Row("dump", INICIO, false));
	}

	@Test
	void retirarMarcaSoloLosQueFaltanYNoBorraNada() {
		store.watchedSince("dump", INICIO);
		store.watchedSince("rsync", INICIO);
		store.watchedSince("vzdump", INICIO);

		store.retireMissing(List.of("rsync", "rsync", "no-existe"));

		assertThat(rows()).containsExactly(new Row("dump", INICIO, true), new Row("rsync", INICIO, false),
				new Row("vzdump", INICIO, true));
	}

	@Test
	void unaListaVaciaRetiraTodosYRepetirloNoCambiaNada() {
		store.watchedSince("dump", INICIO);
		store.watchedSince("rsync", INICIO);

		store.retireMissing(List.of());
		store.retireMissing(List.of());

		assertThat(rows()).containsExactly(new Row("dump", INICIO, true), new Row("rsync", INICIO, true));
	}

	@Test
	void conLaTablaVaciaRetirarNoCreaFilas() {
		store.retireMissing(List.of("dump"));
		store.retireMissing(List.of());

		assertThat(rows()).isEmpty();
	}

	@Test
	void unRetiradoVueltoAVerEmpiezaDeNuevoYYaNoSeMueve() {
		store.watchedSince("dump", INICIO);
		store.retireMissing(List.of());

		assertThat(store.watchedSince("dump", DESPUES)).isEqualTo(DESPUES);
		assertThat(rows()).containsExactly(new Row("dump", DESPUES, false));
		assertThat(store.watchedSince("dump", DESPUES.plusSeconds(60))).isEqualTo(DESPUES);
	}

	@Test
	void declararloEnLaListaNoLeQuitaLaMarcaDeRetirado() {
		store.watchedSince("dump", INICIO);
		store.retireMissing(List.of());

		store.retireMissing(List.of("dump"));

		assertThat(rows()).containsExactly(new Row("dump", INICIO, true));
	}

	@ParameterizedTest
	@ValueSource(strings = {"O'Brien", "x'; UPDATE job_watch SET retired = true; --", "' OR '1'='1", "%", "_", "a,b",
			"{dump}"})
	void unIdHostilNoTocaAOtros(String hostile) {
		store.watchedSince("dump", INICIO);
		store.watchedSince(hostile, INICIO);

		store.retireMissing(List.of(hostile));

		assertThat(rows()).containsExactlyInAnyOrder(new Row("dump", INICIO, true), new Row(hostile, INICIO, false));
	}

	@Test
	void unaListaEnormeNoRetiraALosDeclarados() {
		store.watchedSince("dump", INICIO);
		store.watchedSince("rsync", INICIO);
		List<String> declared = new ArrayList<>();
		for (int i = 0; i < 70_000; i++) {
			declared.add("trabajo-" + i);
		}
		declared.add("dump");

		store.retireMissing(declared);

		assertThat(rows()).containsExactly(new Row("dump", INICIO, false), new Row("rsync", INICIO, true));
	}

	@Test
	void laHoraGuardadaNoDependeDeLaZonaDeLaJvm() {
		TimeZone previous = TimeZone.getDefault();
		try {
			TimeZone.setDefault(TimeZone.getTimeZone("Pacific/Kiritimati"));
			store.watchedSince("dump", INICIO);
			TimeZone.setDefault(TimeZone.getTimeZone("America/New_York"));

			assertThat(store.watchedSince("dump", DESPUES)).isEqualTo(INICIO);
			assertThat(rows()).containsExactly(new Row("dump", INICIO, false));
		} finally {
			TimeZone.setDefault(previous);
		}
	}

	@ParameterizedTest
	@ValueSource(strings = {"watchedSince", "retireMissing"})
	@ExtendWith(OutputCaptureExtension.class)
	void unFalloDeConexionSaleComoExcepcionSinLaContrasena(String operation, CapturedOutput output) {
		String password = "clave-secreta-que-no-debe-salir";
		// el puerto 1 no lo escucha nadie
		JdbcWatchStore unreachable = new JdbcWatchStore(
				new DriverManagerDataSource("jdbc:postgresql://127.0.0.1:1/vigia", TestPostgres.APP, password));

		Throwable error = catchThrowable(() -> {
			if (operation.equals("watchedSince")) {
				unreachable.watchedSince("dump", INICIO);
			} else {
				unreachable.retireMissing(List.of("dump"));
			}
		});

		assertThat(error).isInstanceOf(DataAccessException.class);
		StringWriter trace = new StringWriter();
		error.printStackTrace(new PrintWriter(trace));
		assertThat(trace.toString()).doesNotContain(password);
		assertThat(output.getAll()).doesNotContain(password);
	}
}
