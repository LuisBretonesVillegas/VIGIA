package dev.luisbretones.vigia.regression;

import java.sql.Connection;

import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import dev.luisbretones.vigia.persistence.JdbcDatabaseProbe;
import dev.luisbretones.vigia.support.TestPostgres;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * Con la fila de la sonda bloqueada, cerrar el socket no basta: PostgreSQL
 * seguía esperando el bloqueo y cada pasada ocupaba otra sesión hasta agotar
 * las conexiones.
 */
class LockedProbeRowDoesNotPileUpConnectionsTest {

	@Test
	void cadaSondaBloqueadaSueltaSuSesionDelServidor() throws Exception {
		TestPostgres database = TestPostgres.migratedDatabase();
		try (HikariDataSource pool = new HikariDataSource(); Connection lock = database.owner().getConnection()) {
			pool.setJdbcUrl(database.url());
			pool.setUsername(TestPostgres.APP);
			pool.setPassword(TestPostgres.APP_PASSWORD);
			pool.setMaximumPoolSize(3);
			// como en application.properties
			pool.addDataSourceProperty("socketTimeout", "10");
			JdbcDatabaseProbe probe = new JdbcDatabaseProbe(pool);
			lock.setAutoCommit(false);
			lock.createStatement().execute("UPDATE database_probe SET checked_at = now()");

			for (int i = 0; i < 3; i++) {
				assertThat(catchThrowable(probe::run)).isNotNull();
			}

			assertThat(new JdbcTemplate(database.app()).queryForObject("SELECT count(*) FROM pg_stat_activity"
					+ " WHERE datname = current_database() AND wait_event_type = 'Lock'", Integer.class)).isZero();
		}
	}
}
