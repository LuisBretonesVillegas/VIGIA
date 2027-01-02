package dev.luisbretones.vigia.config;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.luisbretones.vigia.job.JobDefinition;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MaxRuntimeConfigTest {

	@TempDir
	Path tempDir;

	private JobDefinition load(String line) throws IOException {
		Path file = Files.writeString(tempDir.resolve("config.yml"), """
				checks:
				  - name: web
				    type: http
				    target: http://127.0.0.1/
				    interval_seconds: 60
				    failures_before_alert: 3
				jobs:
				  - id: vzdump
				    schedule: "0 2 * * *"
				    grace: PT6H
				    token_sha256: "%s"
				%s
				""".formatted("a".repeat(64), line));
		return ChecksConfigLoader.load(file).jobs().getFirst();
	}

	@Test
	void esOpcional() throws IOException {
		assertThat(load("").maxRuntime()).isNull();
	}

	@ParameterizedTest
	@ValueSource(strings = {"PT1S", "PT4H", "P7D"})
	void seLeeDentroDeSusLimites(String value) throws IOException {
		assertThat(load("    max_runtime: " + value).maxRuntime()).isEqualTo(Duration.parse(value));
	}

	// un valor malo nunca se toma por "sin máximo": el atasco quedaría sin vigilar
	@ParameterizedTest
	@ValueSource(strings = {"PT0S", "PT-1H", "P7DT1S", "4h", "14400", "", "\"\"", "null", "[PT4H]"})
	void unValorMaloEsErrorYDiceElTrabajo(String value) {
		assertThatThrownBy(() -> load("    max_runtime: " + value)).isInstanceOf(ConfigException.class)
				.hasMessageContainingAll("vzdump", "max_runtime").hasMessageNotContaining("desconocida");
	}
}
