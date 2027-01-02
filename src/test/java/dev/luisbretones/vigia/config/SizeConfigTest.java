package dev.luisbretones.vigia.config;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import dev.luisbretones.vigia.job.JobDefinition;
import dev.luisbretones.vigia.job.SizeLimit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SizeConfigTest {

	@TempDir
	Path tempDir;

	private JobDefinition load(String lines) throws IOException {
		Path file = Files.writeString(tempDir.resolve("config.yml"), """
				checks:
				  - name: web
				    type: http
				    target: http://127.0.0.1/
				    interval_seconds: 60
				    failures_before_alert: 3
				jobs:
				  - id: dump
				    schedule: "0 2 * * *"
				    grace: PT6H
				    token_sha256: "%s"
				%s
				""".formatted("a".repeat(64), lines));
		return ChecksConfigLoader.load(file).jobs().getFirst();
	}

	@Test
	void esOpcional() throws IOException {
		assertThat(load("").size()).isNull();
	}

	@ParameterizedTest
	@CsvSource({"0.5,50", "0.05,5", "0.3,30", "0.99,99", "0.01,1"})
	void laCaidaMaximaSeLeeEntreComillas(String value, int percent) throws IOException {
		assertThat(load("    anomaly: \"" + value + "\"").size()).isEqualTo(new SizeLimit(percent, null));
	}

	@Test
	void laFechaSeLeeEntreComillas() throws IOException {
		assertThat(load("    anomaly: \"0.5\"\n    size_since: \"2027-01-10\"").size())
				.isEqualTo(new SizeLimit(50, LocalDate.parse("2027-01-10")));
	}

	// un valor malo nunca se toma por "sin límite": se creería vigilado
	@ParameterizedTest
	@ValueSource(strings = {"0.5", "\"0\"", "\"0.0\"", "\"0.00\"", "\"1\"", "\"1.0\"", "\"-0.5\"", "\"0,5\"", "\"50%\"",
			"\"50\"", "\".5\"", "\"0.555\"", "\" 0.5\"", "\"0.٥\"", "\"\"", "null", "", "[\"0.5\"]"})
	void unaCaidaMalEscritaEsErrorYDiceElTrabajo(String value) {
		assertThatThrownBy(() -> load("    anomaly: " + value)).isInstanceOf(ConfigException.class)
				.hasMessageContainingAll("dump", "anomaly").hasMessageNotContaining("desconocida");
	}

	// sin comillas, YAML la toma por una fecha
	@ParameterizedTest
	@ValueSource(strings = {"2027-01-10", "\"2027-02-30\"", "\"10/01/2027\"", "\"2027-1-5\"", "\"ayer\"", "\"\"",
			"null", "\"2027-01-10T02:00:00\""})
	void unaFechaMalEscritaEsErrorYDiceElTrabajo(String value) {
		assertThatThrownBy(() -> load("    anomaly: \"0.5\"\n    size_since: " + value))
				.isInstanceOf(ConfigException.class).hasMessageContainingAll("dump", "size_since")
				.hasMessageNotContaining("desconocida");
	}

	@Test
	void laFechaSinAnomalyEsError() {
		assertThatThrownBy(() -> load("    size_since: \"2027-01-10\"")).isInstanceOf(ConfigException.class)
				.hasMessageContainingAll("dump", "size_since", "anomaly");
	}
}
