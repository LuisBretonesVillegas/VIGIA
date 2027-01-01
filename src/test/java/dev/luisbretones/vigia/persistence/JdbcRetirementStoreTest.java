package dev.luisbretones.vigia.persistence;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

import dev.luisbretones.vigia.job.Retirement;
import dev.luisbretones.vigia.support.TestPostgres;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JdbcRetirementStoreTest {

	private static final Instant INICIO = Instant.parse("2001-06-10T00:20:00Z");

	private TestPostgres database;
	private JdbcWatchStore store;
	private JdbcTemplate owner;

	@BeforeEach
	void crearStore() {
		database = TestPostgres.migratedDatabase();
		store = new JdbcWatchStore(database.app());
		owner = new JdbcTemplate(database.owner());
	}

	private void watch(String... jobIds) {
		for (String jobId : jobIds) {
			store.watchedSince(jobId, INICIO);
		}
	}

	private Instant databaseClock() {
		return owner.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class).toInstant();
	}

	/** La marca leída sin pasar por el store. Null si no la hay. */
	private Instant mark(String jobId) {
		OffsetDateTime at = owner.queryForObject("SELECT unreported_retirement FROM job_watch WHERE job_id = ?",
				OffsetDateTime.class, jobId);
		return at == null ? null : at.toInstant();
	}

	private void setMark(String jobId, String at) {
		owner.update("UPDATE job_watch SET retired = true, unreported_retirement = ? WHERE job_id = ?",
				OffsetDateTime.ofInstant(Instant.parse(at), ZoneOffset.UTC), jobId);
	}

	@Test
	void retirarMarcaConLaHoraDeLaBaseEnLaMismaSentenciaQueLimpiaElEstado() {
		watch("dump", "rsync", "sin-estado");
		owner.update("INSERT INTO job_state (job_id, status, pending_alert, updated_at)"
				+ " VALUES ('dump', 'DOWN', 'viejo', '2000-01-01T00:00:00Z')");
		Instant before = databaseClock();

		store.retireMissing(List.of("rsync"));

		assertThat(mark("dump")).isBetween(before, databaseClock());
		assertThat(mark("sin-estado")).isEqualTo(mark("dump"));
		assertThat(mark("rsync")).isNull();
		// now() es la hora de la transacción: iguales solo si fue una sola
		assertThat(owner.queryForObject("SELECT updated_at FROM job_state", OffsetDateTime.class).toInstant())
				.isEqualTo(mark("dump"));
		assertThat(store.unreported()).containsExactly(new Retirement("dump", mark("dump"), false),
				new Retirement("sin-estado", mark("sin-estado"), false));
	}

	@Test
	void siNoSePuedeLimpiarElEstadoNiSeRetiraNiSeMarca() {
		watch("dump");
		owner.execute("REVOKE UPDATE ON job_state FROM " + TestPostgres.APP);

		assertThatThrownBy(() -> store.retireMissing(List.of())).isInstanceOf(DataAccessException.class);

		assertThat(owner.queryForObject("SELECT retired FROM job_watch", Boolean.class)).isFalse();
		assertThat(mark("dump")).isNull();
	}

	@Test
	void unaSegundaLlamadaNoMueveLaHoraNiVuelveAMarcarLoAvisado() {
		watch("dump", "rsync");
		store.retireMissing(List.of());
		Instant first = mark("dump");

		store.retireMissing(List.of());
		assertThat(mark("dump")).isEqualTo(first);

		store.markReported(store.unreported());
		store.retireMissing(List.of());

		assertThat(store.unreported()).isEmpty();
		assertThat(mark("dump")).isNull();
		assertThat(mark("rsync")).isNull();
	}

	@Test
	void sinNadaRetiradoNoHayNadaQueAvisar() {
		assertThat(store.unreported()).isEmpty();
		watch("dump");

		assertThat(store.unreported()).isEmpty();
		store.markReported(List.of());
		store.markReported(List.of(new Retirement("no-existe", INICIO, false)));
	}

	@Test
	void unTrabajoVueltoAVigilarConservaLaMarcaYSaleComoVigiladoOtraVez() {
		watch("dump");
		store.retireMissing(List.of());
		Instant at = mark("dump");

		store.watchedSince("dump", INICIO.plusSeconds(60));

		assertThat(store.unreported()).containsExactly(new Retirement("dump", at, true));
		store.markReported(store.unreported());
		assertThat(store.unreported()).isEmpty();
	}

	@Test
	void retiradoDosVecesAntesDeAvisarQuedaSoloLaMasReciente() {
		watch("dump");
		store.retireMissing(List.of());
		Instant first = mark("dump");
		store.watchedSince("dump", INICIO.plusSeconds(60));

		store.retireMissing(List.of());

		assertThat(mark("dump")).isAfter(first);
		assertThat(store.unreported()).containsExactly(new Retirement("dump", mark("dump"), false));
	}

	@Test
	void marcarConUnaHoraViejaNoBorraLaRetiradaMasNueva() {
		watch("dump");
		store.retireMissing(List.of());
		List<Retirement> old = store.unreported();
		store.watchedSince("dump", INICIO.plusSeconds(60));
		store.retireMissing(List.of());
		Instant newer = mark("dump");

		store.markReported(old);

		assertThat(mark("dump")).isEqualTo(newer);
		// ni por un microsegundo, en ningún sentido
		store.markReported(List.of(new Retirement("dump", newer.minusNanos(1000), false)));
		store.markReported(List.of(new Retirement("dump", newer.plusNanos(1000), false)));
		assertThat(mark("dump")).isEqualTo(newer);
		store.markReported(List.of(new Retirement("dump", newer, false)));
		assertThat(mark("dump")).isNull();
	}

	@Test
	void losMicrosegundosLeidosSirvenParaMarcarYElOrdenEsPorHoraEId() {
		watch("zeta", "beta", "alfa");
		setMark("zeta", "2027-01-01T10:00:00.000001Z");
		setMark("beta", "2027-01-01T10:00:00.999999Z");
		setMark("alfa", "2027-01-01T10:00:00.999999Z");

		List<Retirement> read = store.unreported();

		assertThat(read).containsExactly(new Retirement("zeta", Instant.parse("2027-01-01T10:00:00.000001Z"), false),
				new Retirement("alfa", Instant.parse("2027-01-01T10:00:00.999999Z"), false),
				new Retirement("beta", Instant.parse("2027-01-01T10:00:00.999999Z"), false));
		store.markReported(read);
		assertThat(store.unreported()).isEmpty();
	}

	@Test
	@ExtendWith(OutputCaptureExtension.class)
	void cadaIdRetiradoSaleEnElLogUnaSolaVez(CapturedOutput output) {
		watch("dump-retirado", "rsync-retirado", "sigue-declarado");

		store.retireMissing(List.of("sigue-declarado"));
		store.retireMissing(List.of("sigue-declarado"));

		assertThat(output.getAll()).containsOnlyOnce("dump-retirado").containsOnlyOnce("rsync-retirado")
				.doesNotContain("sigue-declarado").doesNotContain(TestPostgres.APP_PASSWORD);
	}
}
