package dev.luisbretones.vigia.scheduler;

import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Lo que Vigía sabe, en el formato de texto 0.0.4 de Prometheus. Solo lee de
 * memoria y sin cerrojos: no puede frenar ninguna tarea.
 */
public final class MetricsText implements Supplier<String> {

	private final CheckScheduler checks;
	private final JobScheduler jobs;
	private final LongSupplier nanoTime;

	public MetricsText(CheckScheduler checks, JobScheduler jobs) {
		this(checks, jobs, System::nanoTime);
	}

	MetricsText(CheckScheduler checks, JobScheduler jobs, LongSupplier nanoTime) {
		this.checks = checks;
		this.jobs = jobs;
		this.nanoTime = nanoTime;
	}

	@Override
	public String get() {
		long now = nanoTime.getAsLong();
		StringBuilder text = new StringBuilder();

		gauge(text, "vigia_check_state", "Check: 1 bien, 0 caído, -1 no se sabe.");
		for (Vital check : checks.checks()) {
			sample(text, "vigia_check_state", "vigia_check", name(check), state(check.health(now)));
		}
		gauge(text, "vigia_check_seconds_since_good_pass", "Segundos desde la última pasada terminada.");
		for (Vital check : checks.checks()) {
			sample(text, "vigia_check_seconds_since_good_pass", "vigia_check", name(check), sincePass(check, now));
		}

		List<Vital> watched = jobs.jobs();
		gauge(text, "vigia_job_state", "Trabajo: 1 bien, 0 caído, -1 no se sabe.");
		for (Vital job : watched) {
			sample(text, "vigia_job_state", "vigia_job", name(job), state(job.health(now)));
		}
		Map<String, JobSummary> summaries = jobs.summaries();
		gauge(text, "vigia_job_last_success_timestamp_seconds", "Último éxito. Falta si no hay o no se sabe.");
		for (Vital job : watched) {
			JobSummary summary = summaries.get(name(job));
			if (summary != null && summary.lastSuccess() != null) {
				sample(text, "vigia_job_last_success_timestamp_seconds", "vigia_job", name(job),
						Long.toString(summary.lastSuccess().getEpochSecond()));
			}
		}
		gauge(text, "vigia_job_deadline_timestamp_seconds", "Plazo del trabajo. Falta si no se sabe.");
		for (Vital job : watched) {
			JobSummary summary = summaries.get(name(job));
			if (summary != null) {
				sample(text, "vigia_job_deadline_timestamp_seconds", "vigia_job", name(job),
						Long.toString(summary.deadline().getEpochSecond()));
			}
		}

		Vital database = checks.database();
		gauge(text, "vigia_database_state", "Base de datos: 1 responde, 0 no responde, -1 no se sabe.");
		text.append("vigia_database_state ").append(state(database.health(now))).append('\n');

		// los checks van aparte: uno podría llamarse como una tarea y repetir su serie
		List<Vital> tasks = jobs.vitals();
		gauge(text, "vigia_task_seconds_since_good_pass",
				"Segundos desde la última pasada buena. +Inf si no ha habido.");
		sample(text, "vigia_task_seconds_since_good_pass", "vigia_task", name(database), sincePass(database, now));
		for (Vital task : tasks) {
			sample(text, "vigia_task_seconds_since_good_pass", "vigia_task", name(task), sincePass(task, now));
		}

		gauge(text, "vigia_tasks_with_undelivered_alerts",
				"Tareas con avisos sin entregar. Los trabajos cuentan como una.");
		long undelivered = undelivered(checks.vitals()) + undelivered(tasks);
		text.append("vigia_tasks_with_undelivered_alerts ").append(undelivered).append('\n');
		return text.toString();
	}

	private static String name(Vital vital) {
		return vital.task().name();
	}

	private static long undelivered(List<Vital> tasks) {
		return tasks.stream().filter(vital -> vital.task().undelivered()).count();
	}

	private static String state(Health health) {
		return switch (health) {
			case GOOD -> "1";
			case DOWN -> "0";
			case UNKNOWN -> "-1";
		};
	}

	private static String sincePass(Vital vital, long now) {
		var seconds = vital.task().secondsSinceGoodPass(now);
		return seconds.isPresent() ? Long.toString(seconds.getAsLong()) : "+Inf";
	}

	private static void gauge(StringBuilder text, String metric, String help) {
		text.append("# HELP ").append(metric).append(' ').append(help).append('\n');
		text.append("# TYPE ").append(metric).append(" gauge\n");
	}

	private static void sample(StringBuilder text, String metric, String label, String name, String value) {
		String escaped = name.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n");
		text.append(metric).append('{').append(label).append("=\"").append(escaped).append("\"} ").append(value)
				.append('\n');
	}
}
