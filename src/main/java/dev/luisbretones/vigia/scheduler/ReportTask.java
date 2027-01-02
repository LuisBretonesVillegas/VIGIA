package dev.luisbretones.vigia.scheduler;

import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;

import dev.luisbretones.vigia.alert.AlertNotifier;
import dev.luisbretones.vigia.job.SizeReading;
import dev.luisbretones.vigia.persistence.DatabaseErrors;
import dev.luisbretones.vigia.report.ReportFacts;
import dev.luisbretones.vigia.report.ReportStore;
import dev.luisbretones.vigia.state.ServiceStatus;

/**
 * El informe de los lunes a las 09:00 de Madrid. Se envía y después se apunta:
 * si Vigía muere entre medias se repite, que es mejor que perderlo.
 */
final class ReportTask extends AlertingTask {

	private static final Logger log = LoggerFactory.getLogger(ReportTask.class);
	private static final ZoneId MADRID = ZoneId.of("Europe/Madrid");
	private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("dd/MM/yyyy").withZone(MADRID);
	private static final int HOUR = 9;
	private static final Duration WEEK = Duration.ofDays(7);
	// una pasada por minuto: lo mismo que tarda el aviso de trabajos sin comprobar
	private static final int MAX_WAITS = 15;
	private static final int MAX_CHECK_NAME = 60;

	private final List<String> jobIds;
	private final Supplier<Map<String, JobSummary>> summaries;
	private final ReportStore store;
	private final Clock clock;
	// enviado, pero aún sin apuntar en la base
	private Instant sentSlot;
	private int waits;

	/**
	 * summaries: los trabajos leídos en la última pasada, o null si aún no ha
	 * habido ninguna.
	 */
	ReportTask(List<String> jobIds, Supplier<Map<String, JobSummary>> summaries, ReportStore store, Clock clock,
			AlertNotifier notifier) {
		super("informe semanal", notifier, null);
		this.jobIds = jobIds;
		this.summaries = summaries;
		this.store = store;
		this.clock = clock;
	}

	@Override
	void examine() {
		try {
			saveSent();
			Map<String, JobSummary> jobs = summaries.get();
			if (jobs == null) {
				return;
			}
			Instant now = clock.instant();
			ZonedDateTime slot = lastMonday(now);
			Instant last = store.lastSlot();
			if (last.isAfter(slot.plusWeeks(1).toInstant())) {
				// el reloj estuvo muy adelantado: si no, no habría informes hasta esa fecha
				store.saveSlot(slot.toInstant());
				return;
			}
			if (!last.isBefore(slot.toInstant())) {
				return;
			}
			// quizá la base acaba de volver: la pasada siguiente los leerá
			if (!jobs.keySet().containsAll(jobIds) && waits < MAX_WAITS) {
				waits++;
				return;
			}
			// se rehace en cada intento: nunca sale un "bien" de hace horas
			String text = text(now, slot.plusWeeks(1), jobs, store.facts(jobIds, now.minus(WEEK)));
			if (send(AlertText.append(null, text))) {
				sentSlot = slot.toInstant();
				waits = 0;
				saveSent();
			}
		} catch (DataAccessException e) {
			logSafely(() -> log.error("el informe semanal espera a la base: {}", DatabaseErrors.describe(e)));
		}
	}

	private void saveSent() {
		if (sentSlot != null) {
			store.saveSlot(sentSlot);
			sentSlot = null;
		}
	}

	@Override
	void store(String pendingAlert) {
		// vacío a propósito: aquí no queda nada pendiente, el texto se rehace
	}

	private static ZonedDateTime lastMonday(Instant now) {
		ZonedDateTime local = now.atZone(MADRID);
		ZonedDateTime monday = local.toLocalDate().with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
				.atTime(HOUR, 0).atZone(MADRID);
		return monday.isAfter(local) ? monday.minusWeeks(1) : monday;
	}

	/** Lo menos importante, al final: es lo que se cortaría si no cabe. */
	private String text(Instant now, ZonedDateTime next, Map<String, JobSummary> jobs, ReportFacts facts) {
		List<String> attention = new ArrayList<>();
		List<String> learning = new ArrayList<>();
		List<String> grown = new ArrayList<>();
		for (String id : jobIds) {
			JobSummary job = jobs.get(id);
			String problem = problem(job, facts.watchedSince().get(id), now);
			if (problem != null) {
				attention.add(id + " (" + problem + ")");
				continue;
			}
			SizeReading size = job.size();
			if (job.sizeWatched() && (size == null || size.reference() == 0)) {
				int known = size == null ? 0 : Math.min(SizeReading.WINDOW, size.known() + 1);
				learning.add(id + " (" + known + " de " + SizeReading.WINDOW + ")");
			} else if (size != null && size.bytes() > 2 * size.reference()) {
				grown.add(id + " (" + AlertText.size(size.bytes()) + ", lo normal " + AlertText.size(size.reference())
						+ ")");
			}
		}
		List<String> lines = new ArrayList<>();
		lines.add("📋 Vigía, 7 días hasta el " + DAY.format(now));
		if (jobIds.isEmpty()) {
			lines.add("Sin trabajos declarados.");
		} else {
			lines.add("Trabajos bien: " + (jobIds.size() - attention.size()) + " de " + jobIds.size() + ".");
			if (!attention.isEmpty()) {
				lines.add("Atención: " + AlertText.list(attention) + ".");
			}
			lines.add("Avisos: " + facts.good() + " de éxito y " + facts.failed() + " de fallo.");
		}
		List<String> down = facts.downChecks().stream().map(name -> AlertText.cut(name, MAX_CHECK_NAME)).toList();
		lines.add("Checks caídos: " + (down.isEmpty() ? "ninguno" : AlertText.list(down)) + ".");
		lines.add("Próximo informe: lunes " + DAY.format(next) + " a las 09:00. Si no llega, revisa Vigía.");
		if (!learning.isEmpty()) {
			lines.add("Aprendiendo su tamaño: " + AlertText.list(learning) + ".");
		}
		if (!grown.isEmpty()) {
			lines.add("Ocupan más del doble: " + AlertText.list(grown) + ".");
		}
		return String.join("\n", lines.stream().map(AlertText::singleLine).toList());
	}

	/** Por qué no se puede decir que está bien; null si lo está. */
	private static String problem(JobSummary job, Instant watchedSince, Instant now) {
		if (job == null) {
			return "no se ha podido leer";
		}
		if (watchedSince == null) {
			return "consta como retirado";
		}
		// como en el plazo: un éxito de antes de vigilarlo no cuenta
		boolean hasCopy = job.lastSuccess() != null && job.lastSuccess().isAfter(watchedSince);
		String last = hasCopy ? ", último aviso de éxito " + DAY.format(job.lastSuccess()) : "";
		if (job.status() == ServiceStatus.DOWN) {
			return "caído" + (hasCopy ? last : ", sin ningún aviso de éxito");
		}
		if (!now.isBefore(job.deadline())) {
			// la pasada aún no lo ha visto
			return "plazo vencido" + last;
		}
		if (!hasCopy) {
			return "aún no ha hecho ninguna copia";
		}
		return job.lastSuccess().isBefore(now.minus(WEEK)) ? "en plazo" + last : null;
	}
}
