package dev.luisbretones.vigia;

import java.util.Arrays;
import java.util.logging.LogManager;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

import ch.qos.logback.classic.Level;
import dev.luisbretones.vigia.persistence.DatabaseMigration;

@SpringBootApplication
public class VigiaApplication {

	private static final String MIGRATE = "--vigia.migrate";

	public static void main(String[] args) {
		// un argumento mal escrito no puede acabar vigilando en vez de migrar
		if (Arrays.stream(args).anyMatch(arg -> arg.startsWith(MIGRATE) && !arg.equals(MIGRATE))) {
			System.err.println("Argumento no válido: para migrar es " + MIGRATE + ", sin nada más");
			System.exit(2);
		}
		if (Arrays.asList(args).contains(MIGRATE)) {
			silenceLogs();
			System.exit(DatabaseMigration.run(System.getenv(), System.out, System.err));
		}
		SpringApplication.run(VigiaApplication.class, args);
	}

	// los logs de Flyway y del driver pueden llevar la URL
	private static void silenceLogs() {
		((ch.qos.logback.classic.Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME)).setLevel(Level.OFF);
		// el driver escribe en java.util.logging
		LogManager.getLogManager().reset();
	}

}
