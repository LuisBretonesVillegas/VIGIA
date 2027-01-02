package dev.luisbretones.vigia.persistence;

import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.jdbc.core.JdbcTemplate;

import dev.luisbretones.vigia.support.TestPostgres;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.assertj.core.api.Assertions.within;

/** V11: el último informe semanal atendido. */
class WeeklyReportMigrationTest {

	private final TestPostgres database = TestPostgres.migratedDatabase();

	@Test
	void unaBaseConV10GanaLaTablaConLaHoraDeLaMigracion() {
		TestPostgres old = TestPostgres.emptyDatabase();
		Flyway.configure().dataSource(old.owner()).target("10").load().migrate();

		assertThat(old.migrate()).isEqualTo(1);

		assertThat(new JdbcReportStore(old.app()).lastSlot()).isCloseTo(Instant.now(), within(Duration.ofMinutes(1)));
	}

	@Test
	void vigiaAppPuedeLeerYCambiarLaHora() {
		JdbcReportStore store = new JdbcReportStore(database.app());
		Instant slot = Instant.parse("2027-06-14T07:00:00Z");
		store.saveSlot(slot);

		assertThat(store.lastSlot()).isEqualTo(slot);
	}

	@ParameterizedTest
	@CsvSource(delimiter = '|', value = {"DELETE FROM weekly_report|42501", "TRUNCATE weekly_report|42501",
			"INSERT INTO weekly_report (last_slot) VALUES (now())|42501",
			"UPDATE weekly_report SET only_row = true|42501", "UPDATE weekly_report SET last_slot = NULL|23502"})
	void vigiaAppNoPuedeHacerNadaMas(String sql, String expected) {
		Throwable error = catchThrowable(() -> new JdbcTemplate(database.app()).execute(sql));

		assertThat(error).as(sql).isNotNull();
		assertThat(((SQLException) error.getCause()).getSQLState()).isEqualTo(expected);
	}
}
