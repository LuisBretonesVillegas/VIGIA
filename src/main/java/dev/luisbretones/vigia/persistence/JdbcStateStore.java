package dev.luisbretones.vigia.persistence;

import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Semaphore;

import javax.sql.DataSource;

import org.springframework.jdbc.core.JdbcTemplate;

import dev.luisbretones.vigia.state.SavedState;
import dev.luisbretones.vigia.state.ServiceStatus;
import dev.luisbretones.vigia.state.StateStore;

/**
 * Estado de los checks en la tabla check_state de PostgreSQL.
 */
public final class JdbcStateStore implements StateStore {

	private final JdbcTemplate jdbc;
	// con un hilo por check, la sonda y los trabajos podrían quedarse sin conexión
	private final Semaphore saves = new Semaphore(2, true);

	public JdbcStateStore(DataSource dataSource) {
		this.jdbc = new JdbcTemplate(dataSource);
	}

	@Override
	public Map<String, SavedState> loadAll() {
		Map<String, SavedState> states = new HashMap<>();
		jdbc.query("SELECT check_name, status, pending_alert FROM check_state", row -> {
			states.put(row.getString("check_name"),
					new SavedState(ServiceStatus.valueOf(row.getString("status")), row.getString("pending_alert")));
		});
		return states;
	}

	@Override
	public void save(String checkName, SavedState state) {
		// sin cortar la espera al parar: lo que ya ha cambiado se guarda
		saves.acquireUninterruptibly();
		try {
			write(checkName, state);
		} finally {
			saves.release();
		}
	}

	private void write(String checkName, SavedState state) {
		jdbc.update("""
				INSERT INTO check_state (check_name, status, pending_alert, updated_at)
				VALUES (?, ?, ?, now())
				ON CONFLICT (check_name) DO UPDATE
				SET status = excluded.status, pending_alert = excluded.pending_alert, updated_at = excluded.updated_at
				""", checkName, state.status().name(), state.pendingAlert());
	}

	@Override
	public void resetMissing(Collection<String> configuredNames) {
		jdbc.update("""
				UPDATE check_state SET status = 'UP', pending_alert = NULL, updated_at = now()
				WHERE check_name <> ALL (?) AND (status <> 'UP' OR pending_alert IS NOT NULL)
				""", statement -> statement.setArray(1,
				statement.getConnection().createArrayOf("text", configuredNames.toArray())));
	}
}
