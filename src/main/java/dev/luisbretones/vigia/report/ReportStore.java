package dev.luisbretones.vigia.report;

import java.time.Instant;
import java.util.List;

/** Lo que necesita el informe semanal. */
public interface ReportStore {

	/** La hora del último informe atendido. */
	Instant lastSlot();

	void saveSlot(Instant slot);

	/** Las ejecuciones son las recibidas después de since. */
	ReportFacts facts(List<String> jobIds, Instant since);
}
