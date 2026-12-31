package dev.luisbretones.vigia.job;

import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JobDefinitionTest {

	private static JobSchedule schedule() {
		return JobSchedule.parse("0 2 * * *", Duration.ofHours(2));
	}

	@ParameterizedTest
	@ValueSource(strings = {"a", "7", "dump-documentos", "0-", "a--b",
			// 63 caracteres
			"abcdefghijklmnopqrstuvwxyz0123456789-abcdefghijklmnopqrstuvwxyz"})
	void unIdValidoSeAceptaTalCual(String id) {
		JobSchedule schedule = schedule();

		JobDefinition job = new JobDefinition(id, schedule);

		assertThat(job.id()).isEqualTo(id);
		assertThat(job.schedule()).isSameAs(schedule);
	}

	@ParameterizedTest
	@NullAndEmptySource
	@ValueSource(strings = {
			// 64 caracteres
			"abcdefghijklmnopqrstuvwxyz0123456789-abcdefghijklmnopqrstuvwxyz0",
			// espacios
			" ", " dump", "dump ", "du mp", "\tdump",
			// mayúsculas
			"Dump", "DUMP",
			// saltos de línea y NUL
			"dump\n", "dump\r\n", "\ndump", "dump\nfalso", "dump\u0000", "du\u0000mp",
			// Unicode: eñe, a cirílica, cifra árabe, ancho completo, sustituto suelto
			"ñandu", "dаmp", "dump-١", "ｄｕｍｐ", "dump\uD800", "dump\u2028",
			// guion al principio y otros signos
			"-dump", "-", "du_mp", "du.mp", "../dump", "x'; DROP TABLE job_run; --"})
	void unIdQueNoValeSeRechaza(String id) {
		assertThatThrownBy(() -> new JobDefinition(id, schedule())).isInstanceOf(IllegalArgumentException.class)
				.hasMessageMatching("(?s).*\\S.*");
	}

	@ParameterizedTest
	@ValueSource(strings = {"Secreto-Recibido", "secreto\nERROR linea falsa", "-secreto-recibido"})
	void elMensajeDeRechazoNoRepiteElId(String id) {
		assertThatThrownBy(() -> new JobDefinition(id, schedule())).isInstanceOf(IllegalArgumentException.class)
				.satisfies(error -> assertThat(error.getMessage().toLowerCase()).doesNotContain("secreto"));
	}

	@Test
	void unIdEnormeSeRechazaSinRepetirlo() {
		String id = "a".repeat(1_000_000);

		assertThatThrownBy(() -> new JobDefinition(id, schedule())).isInstanceOf(IllegalArgumentException.class)
				.satisfies(error -> assertThat(error.getMessage()).hasSizeLessThan(500).doesNotContain("aaaaaaaaaa"));
	}

	@Test
	void sinHorarioSeRechaza() {
		assertThatThrownBy(() -> new JobDefinition("dump", null)).isInstanceOf(IllegalArgumentException.class)
				.hasMessageMatching("(?s).*\\S.*");
	}
}
