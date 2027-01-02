package dev.luisbretones.vigia.scheduler;

import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;

import static org.assertj.core.api.Assertions.assertThat;

/** Lo que la pasada cuenta al informe semanal. */
class JobRoundSummariesTest extends JobRoundFixture {

	// con su lectura vieja, el informe diría que está bien
	@Test
	void unTrabajoQueFallaAlLeerseDejaDeEstarAunqueAntesSeLeyera() {
		JobRound round = round("a", "b");
		assertThat(round.summaries()).as("sin ninguna pasada").isNull();
		round.run();
		assertThat(round.summaries()).containsOnlyKeys("a", "b");

		reads.put("a", () -> {
			throw new DataAccessResourceFailureException("base caída");
		});
		round.run();

		assertThat(round.summaries()).containsOnlyKeys("b");
	}
}
