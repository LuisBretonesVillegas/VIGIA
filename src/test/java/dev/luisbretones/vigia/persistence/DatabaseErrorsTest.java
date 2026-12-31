package dev.luisbretones.vigia.persistence;

import java.sql.SQLException;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class DatabaseErrorsTest {

	private static final String SECRET = "secreto-1234";

	@Test
	void describeElTipoYElCodigoSinNingunMensaje() {
		SQLException sql = new SQLException("password=" + SECRET, "28P01");
		sql.setNextException(new SQLException("otra vez " + SECRET));
		Exception error = new IllegalStateException("url con " + SECRET, new RuntimeException(SECRET, sql));

		assertThat(DatabaseErrors.describe(error)).contains("IllegalStateException").contains("28P01")
				.doesNotContain(SECRET);
	}
}
