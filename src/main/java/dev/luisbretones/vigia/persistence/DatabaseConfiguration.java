package dev.luisbretones.vigia.persistence;

import org.springframework.boot.flyway.autoconfigure.FlywayConfigurationCustomizer;
import org.springframework.boot.flyway.autoconfigure.FlywayConnectionDetails;
import org.springframework.boot.flyway.autoconfigure.FlywayMigrationStrategy;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
class DatabaseConfiguration {

	/**
	 * Spring no migra al arrancar, y Vigía tampoco: VigiaRunner, que sabe esperar a
	 * la base, solo valida la versión.
	 */
	@Bean
	FlywayMigrationStrategy migrationStrategy() {
		return flyway -> {
		};
	}

	/**
	 * Spring Boot da a Flyway un DataSource ya hecho, y entonces Flyway ignora
	 * spring.flyway.jdbc-properties. Con la URL crea él la conexión y los tiempos
	 * máximos se aplican.
	 */
	@Bean
	FlywayConfigurationCustomizer flywayConnection(FlywayConnectionDetails details) {
		return configuration -> configuration.dataSource(details.getJdbcUrl(), details.getUsername(),
				details.getPassword());
	}
}
