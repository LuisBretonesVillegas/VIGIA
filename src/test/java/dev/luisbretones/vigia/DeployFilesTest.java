package dev.luisbretones.vigia;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** Los archivos de deploy/ separan la clave de vigia_owner de la de Vigía. */
class DeployFilesTest {

	private static List<String> lines(String file) throws IOException {
		return Files.readAllLines(Path.of("deploy", file)).stream().map(String::strip)
				.filter(line -> !line.startsWith("#")).toList();
	}

	@Test
	void laUnidadDeMigracionEjecutaUnaVezConSuClaveYNoArrancaSola() throws IOException {
		List<String> unit = lines("vigia-migrate.service");

		assertThat(unit).contains("Type=oneshot", "DynamicUser=yes", "EnvironmentFile=/etc/vigia/migrate.env")
				.doesNotContain("[Install]");
		assertThat(unit).filteredOn(line -> line.startsWith("ExecStart=")).singleElement().asString()
				.contains("-jar /opt/vigia/vigia.jar").endsWith("--vigia.migrate");
		assertThat(unit).anyMatch(line -> line.matches("TimeoutStartSec=\\S+"));
	}

	@Test
	void laPlantillaDeMigracionTieneSusTresVariables() throws IOException {
		List<String> template = lines("migrate-env.example");

		assertThat(template).anyMatch(line -> line.startsWith("VIGIA_DB_URL="))
				.anyMatch(line -> line.startsWith("VIGIA_DB_MIGRATION_USER="))
				.anyMatch(line -> line.startsWith("VIGIA_DB_MIGRATION_PASSWORD="));
	}

	@Test
	void vigiaNoRecibeLaClaveDeMigracion() throws IOException {
		assertThat(lines("env.example")).noneMatch(line -> line.startsWith("VIGIA_DB_MIGRATION_"));
		assertThat(Files.readString(Path.of("deploy", "vigia.service"))).doesNotContain("migrate.env");
	}
}
