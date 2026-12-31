package dev.luisbretones.vigia.persistence;

import javax.sql.DataSource;

import org.springframework.jdbc.core.JdbcTemplate;

/** La sonda de la base: comprueba que se puede escribir en ella. */
public final class JdbcDatabaseProbe implements Runnable {

	private final JdbcTemplate sql;

	public JdbcDatabaseProbe(DataSource dataSource) {
		this.sql = new JdbcTemplate(dataSource);
		// menos que socketTimeout: así PostgreSQL cancela la sentencia. Si solo se
		// cierra
		// el socket, su sesión sigue esperando un bloqueo y se acumulan
		sql.setQueryTimeout(5);
	}

	@Override
	public void run() {
		// sin WHERE: exigiría permiso de SELECT
		int rows = sql.update("UPDATE database_probe SET checked_at = now()");
		if (rows != 1) {
			throw new IllegalStateException("database_probe debe tener una fila y la sonda ha cambiado " + rows);
		}
	}
}
