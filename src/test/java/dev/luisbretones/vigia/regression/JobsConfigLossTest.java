package dev.luisbretones.vigia.regression;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.luisbretones.vigia.config.ChecksConfigLoader;
import dev.luisbretones.vigia.config.ConfigException;

/**
 * Trabajos que se perdían en silencio con sintaxis YAML poco común, y mensajes
 * de error que copiaban el archivo sin limpiar.
 */
class JobsConfigLossTest {

	private static final String CHECKS = """
			checks:
			  - name: web
			    type: http
			    target: https://ejemplo.com
			    interval_seconds: 60
			    failures_before_alert: 3
			""";
	private static final String JOB = "{id: a, schedule: \"0 2 * * *\", grace: PT2H}";

	@TempDir
	Path tempDir;

	private Path yaml(String content) throws IOException {
		return Files.writeString(tempDir.resolve("config.yml"), content);
	}

	private String errorOf(String content) throws IOException {
		Path file = yaml(content);
		Throwable error = catchThrowable(() -> ChecksConfigLoader.load(file));
		assertThat(error).as("error al cargar").isInstanceOf(ConfigException.class);
		assertThat(error.getMessage()).hasSizeLessThan(600).doesNotContainPattern("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]");
		return error.getMessage();
	}

	@ParameterizedTest
	@ValueSource(strings = {"<<: {jobs: [" + JOB + "]}\njobs: []\n", "<<: [{jobs: []}, {jobs: [" + JOB + "]}]\n",
			"<<: {jobs: [" + JOB + "]}\n<<: {jobs: []}\n"})
	void fusionarClavesEnLaRaizNoPierdeTrabajos(String merge) throws IOException {
		assertThat(errorOf(CHECKS + merge)).contains("<<");
	}

	@Test
	void fusionarClavesEnUnTrabajoEsError() throws IOException {
		assertThat(errorOf(CHECKS + "jobs:\n  - <<: {grace: P7D}\n    id: a\n    schedule: \"0 2 * * *\"\n"))
				.contains("<<", "trabajo 1");
	}

	@Test
	void unaRaizConEtiquetaOmapNoEscondeClavesRepetidas() throws IOException {
		errorOf("!!omap\n- checks: [{name: web, type: http, target: \"https://ejemplo.com\", interval_seconds: 60,"
				+ " failures_before_alert: 3}]\n- jobs: [" + JOB + "]\n- jobs: []\n");
	}

	@Test
	void unTrabajoConEtiquetaOmapNoEscondeClavesRepetidas() throws IOException {
		assertThat(errorOf(CHECKS + "jobs:\n  - !!omap [id: a, schedule: \"0 2 * * *\", grace: PT2H, grace: P7D]\n"))
				.contains("trabajo 1");
	}

	@Test
	void fusionarClavesEnUnCheckSigueValiendo() throws IOException {
		String content = CHECKS + "  - <<: {type: http, interval_seconds: 5, failures_before_alert: 2}\n"
				+ "    name: otro\n    target: https://otro.com\n    interval_seconds: 30\n";

		assertThat(ChecksConfigLoader.load(yaml(content)).checks().get(1).intervalSeconds()).isEqualTo(30);
	}

	@ParameterizedTest
	@ValueSource(strings = {"  - &a [[*a]]\n", "  - name: &a [[*a]]\n",
			"  - {name: a, type: http, target: b, interval_seconds: &a [[*a]], failures_before_alert: 3}\n"})
	void unaListaQueSeContieneASiMismaEsUnErrorNormal(String entry) throws IOException {
		errorOf("checks:\n" + entry);
	}

	@Test
	void losErroresDeUnCheckSalenRecortadosYLimpios() throws IOException {
		String check = "  - {name: %s, type: %s, target: b, interval_seconds: %s, failures_before_alert: 3}\n";
		String hostile = "\"a\\nERROR\\e[31m" + "x".repeat(2000) + "\"";

		errorOf("checks:\n  - " + hostile + "\n");
		errorOf("checks:\n" + check.formatted("a", hostile, "60"));
		errorOf("checks:\n" + check.formatted("a", "http", hostile));
		errorOf("checks:\n" + check.formatted("\"a\\nb\"", "http", "0"));
		errorOf("checks:\n" + check.formatted("x".repeat(900), "http", "60").repeat(2));
	}

	@ParameterizedTest
	@ValueSource(strings = {"*SECRETO", "!!int SECRETO", "!!float SECRETO", "!!timestamp SECRETO", "!SECRETO x",
			"!SECRETO!x y"})
	void unIdNoValidoNoSalePorUnErrorDeYaml(String id) throws IOException {
		assertThat(errorOf(CHECKS + "jobs:\n  - id: " + id + "\n    schedule: \"0 2 * * *\"\n    grace: PT2H\n"))
				.doesNotContain("SECRETO");
	}

	@Test
	void unErrorDeSintaxisDiceLaLineaSinCopiarElArchivo() throws IOException {
		assertThat(errorOf(CHECKS + "jobs:\n  - id: SECRETO\n    schedule: * * * * *\n")).contains("línea 9")
				.doesNotContain("SECRETO");
	}

	@ParameterizedTest
	@ValueSource(strings = {"", "jobs:\n  - id: a\n    "})
	void unaClaveConCaracteresInvisiblesSaleLimpia(String start) throws IOException {
		assertThat(errorOf(CHECKS + start + "\"mala\\u2028\\u202e\": 1\n")).contains("mala");
	}

	@ParameterizedTest
	@ValueSource(strings = {"jobs: [{? [&a [*a]] : 1}]\n", "? {x: &a {y: *a}}\n: 1\n"})
	void unaClaveQueSeContieneASiMismaEsUnErrorNormal(String entry) throws IOException {
		errorOf(CHECKS + entry);
	}

	@Test
	void unaEtiquetaQueNoEncajaEsUnErrorNormal() throws IOException {
		errorOf(CHECKS + "jobs: !!str []\n");
	}
}
