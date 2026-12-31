package dev.luisbretones.vigia.persistence;

import java.sql.SQLException;

/**
 * Describe un error de base de datos para el log sin su mensaje, que podría
 * llevar la URL o la contraseña.
 */
public final class DatabaseErrors {

	// una cadena de causas puede tener un ciclo: sin tope no acabaría nunca
	private static final int MAX_CAUSES = 50;

	private DatabaseErrors() {
	}

	public static String describe(Throwable error) {
		String type = error.getClass().getSimpleName();
		Throwable cause = error;
		for (int i = 0; i < MAX_CAUSES && cause != null; i++) {
			if (cause instanceof SQLException sql) {
				return type + " (SQLState " + sql.getSQLState() + ")";
			}
			cause = cause.getCause();
		}
		return type;
	}
}
