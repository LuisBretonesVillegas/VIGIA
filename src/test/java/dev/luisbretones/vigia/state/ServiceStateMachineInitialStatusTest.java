package dev.luisbretones.vigia.state;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class ServiceStateMachineInitialStatusTest {

	@Test
	void restauradaEnDownNoRepiteLaCaida() {
		ServiceStateMachine machine = new ServiceStateMachine(1, ServiceStatus.DOWN);

		assertThat(machine.status()).isEqualTo(ServiceStatus.DOWN);
		assertThat(machine.onResult(false)).isEqualTo(AlertEvent.NONE);
		assertThat(machine.onResult(false)).isEqualTo(AlertEvent.NONE);
		assertThat(machine.status()).isEqualTo(ServiceStatus.DOWN);
	}

	@Test
	void restauradaEnDownAvisaUnaSolaVezDeLaRecuperacion() {
		ServiceStateMachine machine = new ServiceStateMachine(3, ServiceStatus.DOWN);

		assertThat(machine.onResult(true)).isEqualTo(AlertEvent.RECOVERED);
		assertThat(machine.onResult(true)).isEqualTo(AlertEvent.NONE);
		assertThat(machine.status()).isEqualTo(ServiceStatus.UP);
	}

	@Test
	void restauradaEnUpAlertaJustoAlLlegarAlUmbral() {
		ServiceStateMachine machine = new ServiceStateMachine(3, ServiceStatus.UP);

		assertThat(machine.status()).isEqualTo(ServiceStatus.UP);
		assertThat(machine.onResult(false)).isEqualTo(AlertEvent.NONE);
		assertThat(machine.onResult(false)).isEqualTo(AlertEvent.NONE);
		assertThat(machine.onResult(false)).isEqualTo(AlertEvent.WENT_DOWN);
	}

	@Test
	void umbralCeroONegativoTambienEsInvalidoConEstadoInicial() {
		assertThatIllegalArgumentException().isThrownBy(() -> new ServiceStateMachine(0, ServiceStatus.UP));
		assertThatIllegalArgumentException().isThrownBy(() -> new ServiceStateMachine(-1, ServiceStatus.DOWN));
	}

	@Test
	void elPaqueteStateNoUsaSpring() throws IOException {
		List<Path> sources;
		try (Stream<Path> files = Files.list(Path.of("src/main/java/dev/luisbretones/vigia/state"))) {
			sources = files.filter(file -> file.toString().endsWith(".java")).toList();
		}

		assertThat(sources).isNotEmpty();
		assertThat(sources).allSatisfy(file -> assertThat(file).content().doesNotContain("org.springframework"));
	}
}
