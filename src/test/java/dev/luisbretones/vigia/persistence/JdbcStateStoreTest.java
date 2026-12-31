package dev.luisbretones.vigia.persistence;

import java.io.IOException;
import java.net.ServerSocket;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import dev.luisbretones.vigia.state.SavedState;
import dev.luisbretones.vigia.state.ServiceStatus;
import dev.luisbretones.vigia.support.TestPostgres;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

class JdbcStateStoreTest {

	private static final SavedState UP = new SavedState(ServiceStatus.UP, null);
	private static final SavedState DOWN = new SavedState(ServiceStatus.DOWN, null);
	private static final SavedState DOWN_PENDIENTE = new SavedState(ServiceStatus.DOWN, "aviso sin enviar");

	private TestPostgres database;
	private JdbcStateStore store;

	@BeforeEach
	void crearStore() {
		database = TestPostgres.migratedDatabase();
		store = new JdbcStateStore(database.app());
	}

	@Test
	void sinFilasDevuelveUnMapaVacio() {
		assertThat(store.loadAll()).isEmpty();
	}

	@Test
	void loGuardadoLoLeeOtraInstancia() {
		store.save("web", DOWN_PENDIENTE);
		store.save("nas", UP);

		assertThat(new JdbcStateStore(database.app()).loadAll()).isEqualTo(Map.of("web", DOWN_PENDIENTE, "nas", UP));
	}

	@Test
	void guardarDosVecesDejaSoloLoUltimo() {
		store.save("web", DOWN_PENDIENTE);
		store.save("web", DOWN);
		store.save("web", DOWN);

		assertThat(store.loadAll()).isEqualTo(Map.of("web", DOWN));
	}

	@Test
	void guardarActualizaLaFecha() {
		store.save("web", UP);
		JdbcTemplate sql = new JdbcTemplate(database.owner());
		sql.update("UPDATE check_state SET updated_at = '2020-01-01T00:00:00Z'");

		store.save("web", DOWN);

		assertThat(sql.queryForObject("SELECT updated_at > '2020-01-02T00:00:00Z' FROM check_state", Boolean.class))
				.isTrue();
	}

	@Test
	void conservaUnaAlertaDe4000CaracteresConSaltosDeLineaYEmojis() {
		String start = "🔴 caída de 'web'; -- \"ñ\"\n🟢 recuperado\n";
		SavedState large = new SavedState(ServiceStatus.DOWN, start + "x".repeat(4000 - start.length()));

		store.save("web", large);

		assertThat(store.loadAll()).isEqualTo(Map.of("web", large));
	}

	@Test
	void guardarUnCheckNoTocaLosDemas() {
		store.save("web", DOWN_PENDIENTE);
		store.save("WEB", UP);
		store.save("web2", UP);

		store.save("web2", DOWN);

		assertThat(store.loadAll()).isEqualTo(Map.of("web", DOWN_PENDIENTE, "WEB", UP, "web2", DOWN));
	}

	@ParameterizedTest
	@ValueSource(strings = {"O'Brien", "\"comillas\"", "x'; DROP TABLE check_state; --", "' OR '1'='1", "%", "_",
			"barra\\", "$1 ? :name {}", "a,b", "ñandú 🔴", "dos\nlíneas"})
	void unNombreHostilSeTrataComoTexto(String name) {
		store.save("vecino", DOWN_PENDIENTE);

		store.save(name, UP);
		store.save(name, DOWN_PENDIENTE);
		assertThat(store.loadAll()).isEqualTo(Map.of("vecino", DOWN_PENDIENTE, name, DOWN_PENDIENTE));

		store.resetMissing(List.of(name));
		assertThat(store.loadAll()).isEqualTo(Map.of("vecino", UP, name, DOWN_PENDIENTE));

		store.resetMissing(List.of("vecino"));
		assertThat(store.loadAll()).isEqualTo(Map.of("vecino", UP, name, UP));
	}

	@Test
	void pendingDownNuncaLlegaALaBase() {
		assertThatThrownBy(() -> store.save("web", new SavedState(ServiceStatus.PENDING_DOWN, null)));

		assertThat(store.loadAll()).isEmpty();
	}

	@Test
	void resetMissingDejaEnUpLosAusentesSinBorrarlosNiTocarElResto() {
		store.save("web", DOWN_PENDIENTE);
		store.save("retirado-caido", DOWN);
		store.save("retirado-pendiente", DOWN_PENDIENTE);
		store.save("retirado-recuperado", new SavedState(ServiceStatus.UP, "recuperación sin enviar"));

		store.resetMissing(List.of("web", "nuevo-sin-fila"));

		assertThat(store.loadAll()).isEqualTo(Map.of("web", DOWN_PENDIENTE, "retirado-caido", UP, "retirado-pendiente",
				UP, "retirado-recuperado", UP));
	}

	@Test
	void resetMissingSinChecksConfiguradosLosDejaTodosEnUp() {
		store.save("web", DOWN_PENDIENTE);

		store.resetMissing(List.of());

		assertThat(store.loadAll()).isEqualTo(Map.of("web", UP));
	}

	@Test
	void sinConexionLanzaErrorSinLaContrasena() throws IOException {
		int freePort;
		try (ServerSocket socket = new ServerSocket(0)) {
			freePort = socket.getLocalPort();
		}
		JdbcStateStore unreachable = new JdbcStateStore(new DriverManagerDataSource(
				"jdbc:postgresql://127.0.0.1:" + freePort + "/vigia", TestPostgres.APP, TestPostgres.APP_PASSWORD));

		Throwable error = catchThrowable(() -> unreachable.save("web", DOWN));

		assertThat(error).isNotNull();
		assertThat(error).hasStackTraceContaining("SQLException");
		assertThat(stackTrace(error)).doesNotContain(TestPostgres.APP_PASSWORD);
	}

	private static String stackTrace(Throwable error) {
		java.io.StringWriter text = new java.io.StringWriter();
		error.printStackTrace(new java.io.PrintWriter(text));
		return text.toString();
	}
}
