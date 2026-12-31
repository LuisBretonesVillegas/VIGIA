package dev.luisbretones.vigia.scheduler;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

class JobTaskMadridTimeTest {

	@Test
	void conLaMaquinaEnOtraZonaLaAlertaVaEnHoraDeMadrid(@TempDir Path dir) throws IOException, InterruptedException {
		// JobTask fija el formato al cargarse la clase: hace falta una JVM nueva
		Path out = dir.resolve("salida.txt");
		ProcessBuilder builder = new ProcessBuilder(ProcessHandle.current().info().command().orElseThrow(),
				"-Duser.timezone=America/New_York", "-Dstdout.encoding=UTF-8", "-cp",
				System.getProperty("java.class.path"), JobTaskZoneProbe.class.getName()).redirectErrorStream(true)
				.redirectOutput(out.toFile());
		builder.environment().clear();

		Process process = builder.start();
		try {
			assertThat(process.waitFor(60, TimeUnit.SECONDS)).as("la JVM hija termina a tiempo").isTrue();
		} finally {
			process.destroyForcibly();
		}

		List<String> lines = Files.readAllLines(out, StandardCharsets.UTF_8);
		assertThat(process.exitValue()).as("salida: %s", lines).isZero();
		assertThat(lines).contains(JobTaskZoneProbe.ZONE + "America/New_York",
				JobTaskZoneProbe.ALERT + JobTaskFixture.caida("10/06/2027 04:00"));
	}
}
