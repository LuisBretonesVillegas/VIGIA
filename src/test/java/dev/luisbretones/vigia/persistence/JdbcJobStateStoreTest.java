package dev.luisbretones.vigia.persistence;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

import dev.luisbretones.vigia.job.JobState;
import dev.luisbretones.vigia.state.ServiceStatus;
import dev.luisbretones.vigia.support.TestPostgres;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** El guardado y la limpieza de job_state al retirar un trabajo. */
class JdbcJobStateStoreTest {

	private static final Instant EXITO = Instant.parse("2027-06-10T00:20:00.123456Z");
	private static final JobState CAIDO = new JobState(ServiceStatus.DOWN, "aviso viejo", EXITO);
	private static final JobState LIMPIO = new JobState(ServiceStatus.UP, null, null);

	private TestPostgres database;
	private JdbcJobStateStore store;
	private JdbcWatchStore watches;

	@BeforeEach
	void crear() {
		database = TestPostgres.migratedDatabase();
		store = new JdbcJobStateStore(database.app());
		watches = new JdbcWatchStore(database.app());
	}

	private void vigilado(String jobId, JobState state) {
		watches.watchedSince(jobId, EXITO);
		store.save(jobId, state);
	}

	private boolean retired(String jobId) {
		return new JdbcTemplate(database.owner()).queryForObject("SELECT retired FROM job_watch WHERE job_id = ?",
				Boolean.class, jobId);
	}

	@Test
	void guardaSustituyeYRecuperaConNulosYTextoHostil() {
		assertThat(store.loadAll()).isEmpty();
		String hostil = "'); DROP TABLE job_state; --\nñ 🔴 " + "x".repeat(4000);

		store.save("dump", new JobState(ServiceStatus.DOWN, null, null));
		store.save("dump", new JobState(ServiceStatus.DOWN, hostil, EXITO));
		store.save("rsync", LIMPIO);

		assertThat(new JdbcJobStateStore(database.app()).loadAll())
				.isEqualTo(Map.of("dump", new JobState(ServiceStatus.DOWN, hostil, EXITO), "rsync", LIMPIO));
	}

	@Test
	void retirarDejaEnUpSinPendientesNiExitoAlRetiradoYNoTocaALosDeclarados() {
		vigilado("dump", CAIDO);
		vigilado("vzdump", new JobState(ServiceStatus.UP, "recuperación sin enviar", EXITO));
		vigilado("rsync", CAIDO);

		watches.retireMissing(List.of("rsync"));

		assertThat(store.loadAll()).isEqualTo(Map.of("dump", LIMPIO, "vzdump", LIMPIO, "rsync", CAIDO));
		assertThat(retired("dump")).isTrue();
		assertThat(retired("rsync")).isFalse();
	}

	@Test
	void conLaListaVaciaLimpiaTodosYNoCreaFilasParaQuienNoTeniaEstado() {
		vigilado("dump", CAIDO);
		watches.watchedSince("sin-estado", EXITO);

		watches.retireMissing(List.of());

		assertThat(store.loadAll()).isEqualTo(Map.of("dump", LIMPIO));
		assertThat(retired("sin-estado")).isTrue();
	}

	@Test
	void siFallaLaLimpiezaTampocoQuedaMarcadoComoRetirado() {
		vigilado("dump", CAIDO);
		new JdbcTemplate(database.owner()).execute("REVOKE UPDATE ON job_state FROM " + TestPostgres.APP);

		assertThatThrownBy(() -> watches.retireMissing(List.of())).isInstanceOf(DataAccessException.class);

		assertThat(retired("dump")).isFalse();
		assertThat(store.loadAll()).isEqualTo(Map.of("dump", CAIDO));
	}
}
