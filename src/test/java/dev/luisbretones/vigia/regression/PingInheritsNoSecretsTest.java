package dev.luisbretones.vigia.regression;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.luisbretones.vigia.check.PingCheck;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * El proceso ping no necesita el token de Telegram ni las contraseñas de la
 * base: no debe heredar el entorno de Vigía.
 */
class PingInheritsNoSecretsTest {

	private static final String SECRET = "secreto-que-ping-no-debe-ver";

	@TempDir
	Path tempDir;

	/** Otra JVM, porque el entorno de la propia no se puede cambiar. */
	static final class PingOnce {
		public static void main(String[] args) {
			System.exit(new PingCheck("127.0.0.1", Duration.ofSeconds(5)).run().success() ? 0 : 1);
		}
	}

	@Test
	void pingNoRecibeLosSecretosDeVigia() throws Exception {
		Path seen = tempDir.resolve("entorno.txt");
		// un ping de mentira que apunta el entorno que recibe
		Files.writeString(tempDir.resolve("ping"), "#!/bin/sh\n/usr/bin/env > '" + seen + "'\n");
		Files.setPosixFilePermissions(tempDir.resolve("ping"), PosixFilePermissions.fromString("rwx------"));
		ProcessBuilder vigia = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
				"-cp", System.getProperty("java.class.path"), PingOnce.class.getName());
		vigia.environment().put("PATH", tempDir + ":/usr/bin:/bin");
		for (String name : new String[]{"VIGIA_TG_TOKEN", "VIGIA_DB_PASSWORD", "VIGIA_DB_MIGRATION_PASSWORD",
				"SPRING_DATASOURCE_PASSWORD"}) {
			vigia.environment().put(name, SECRET);
		}

		Process process = vigia.inheritIO().start();

		assertThat(process.waitFor(20, TimeUnit.SECONDS)).isTrue();
		assertThat(process.exitValue()).as("el check ha usado el ping de mentira").isZero();
		assertThat(seen).content().contains("PATH=").doesNotContain(SECRET);
	}
}
