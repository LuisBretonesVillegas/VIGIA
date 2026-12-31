package dev.luisbretones.vigia.persistence;

import java.sql.SQLException;

/**
 * Describe un error de base de datos para el log sin su mensaje, que podría
 * llevar la URL o la contraseña.
 */
public final class DatabaseErrors {

	private DatabaseErrors() {
	}

	public static String describe(Exception error) {
		String type = error.getClass().getSimpleName();
		for (Throwable cause = error; cause != null; cause = cause.getCause()) {
			if (cause instanceof SQLException sql) {
				return type + " (SQLState " + sql.getSQLState() + ")";
			}
		}
		return type;
	}
}
