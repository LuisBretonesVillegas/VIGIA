package dev.luisbretones.vigia;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import dev.luisbretones.vigia.support.TestPostgres;

@SpringBootTest(properties = "vigia.config=src/test/resources/checks-test.yml")
class VigiaApplicationTests {

	@DynamicPropertySource
	static void baseDeDatos(DynamicPropertyRegistry registry) {
		TestPostgres.migratedDatabase().environment().forEach((name, value) -> registry.add(name, () -> value));
	}

	@Test
	void contextLoads() {
	}

}
