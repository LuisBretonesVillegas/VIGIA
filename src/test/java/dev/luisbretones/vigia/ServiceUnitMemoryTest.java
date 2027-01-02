package dev.luisbretones.vigia;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Sin memoria, Vigía podría seguir en marcha sin vigilar: termina y systemd la
 * levanta.
 */
class ServiceUnitMemoryTest {

	@Test
	void sinMemoriaTerminaYSystemdLaLevanta() throws IOException {
		List<String> unit = Files.readAllLines(Path.of("deploy", "vigia.service"));

		// detrás de -jar sería un argumento de Vigía y no haría nada
		assertThat(unit).filteredOn(line -> line.startsWith("ExecStart=")).singleElement().asString()
				.containsSubsequence("/usr/bin/java ", "-XX:+ExitOnOutOfMemoryError ", "-jar /opt/vigia/vigia.jar");
		assertThat(unit).contains("Restart=on-failure");
	}
}
