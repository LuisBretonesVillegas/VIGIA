package dev.luisbretones.vigia.persistence;

import java.sql.SQLException;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.exception.FlywayValidateException;

/** Comprueba, sin cambiar nada, que la base está en la versión necesaria. */
public final class DatabaseVersion {

	private static final String INSUFFICIENT_PRIVILEGE = "42501";
	// una cadena de causas puede tener un ciclo: sin tope no acabaría nunca
	private static final int MAX_CAUSES = 50;

	private DatabaseVersion() {
	}

	public static void check(Flyway flyway) {
		try {
			flyway.validate();
		} catch (FlywayValidateException e) {
			throw new OutdatedDatabaseException();
		} catch (RuntimeException e) {
			// antes de la V7, vigia_app no puede leer el historial
			if (lacksPrivilege(e)) {
				throw new OutdatedDatabaseException();
			}
			throw e;
		}
	}

	private static boolean lacksPrivilege(Throwable error) {
		Throwable cause = error;
		for (int i = 0; i < MAX_CAUSES && cause != null; i++) {
			if (cause instanceof SQLException sql) {
				return INSUFFICIENT_PRIVILEGE.equals(sql.getSQLState());
			}
			cause = cause.getCause();
		}
		return false;
	}
}
