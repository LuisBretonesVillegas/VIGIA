package dev.luisbretones.vigia.scheduler;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.LongSupplier;

import dev.luisbretones.vigia.alert.AlertNotifier;

/**
 * Una pasada por todos los trabajos, y el aviso de los que no se pueden leer.
 *
 * <p>
 * El tiempo es monótono (nanoTime): un salto del reloj del sistema no puede
 * adelantar ni retrasar el aviso. Todos los leídos en una pasada quedan con la
 * misma marca, tomada al final: así los que fallan a la vez vencen a la vez y
 * dan un solo aviso, aunque las lecturas sean lentas.
 */
final class JobRound extends AlertingTask {

	private static final long LIMIT_NANOS = Duration.ofMinutes(15).toNanos();
	private static final String RECOVERY_ALERT = "🟢 Vigía vuelve a comprobar todos los trabajos.";

	private final Map<String, JobTask> tasks;
	private final LongSupplier nanoTime;
	private final Map<String, Long> lastRead = new HashMap<>();
	private Set<String> late = Set.of();

	JobRound(Map<String, JobTask> tasks, AlertNotifier notifier, LongSupplier nanoTime) {
		super("trabajos sin comprobar", notifier, null);
		this.tasks = tasks;
		this.nanoTime = nanoTime;
		long start = nanoTime.getAsLong();
		tasks.keySet().forEach(id -> lastRead.put(id, start));
	}

	@Override
	void examine() {
		for (JobTask task : tasks.values()) {
			task.run();
			if (Thread.currentThread().isInterrupted()) {
				return;
			}
		}

		long now = nanoTime.getAsLong();
		Set<String> lateNow = new HashSet<>();
		List<String> newlyLate = new ArrayList<>();
		tasks.forEach((id, task) -> {
			if (task.lastReadSucceeded()) {
				lastRead.put(id, now);
			}
			// con resta: nanoTime puede dar la vuelta
			if (now - lastRead.get(id) > LIMIT_NANOS) {
				lateNow.add(id);
				if (!late.contains(id)) {
					newlyLate.add(id);
				}
			}
		});

		// el texto se prepara antes de cambiar nada, como en MonitorTask
		String alerts = null;
		if (!newlyLate.isEmpty()) {
			String total = lateNow.size() > newlyLate.size() ? " (" + lateNow.size() + " en total)" : "";
			alerts = pendingWith("⚠️ Vigía lleva más de 15 minutos sin poder comprobar " + newlyLate.size()
					+ " trabajo(s): " + AlertText.list(newlyLate) + total + ". Si fallan, no se sabrá.");
		} else if (lateNow.isEmpty() && !late.isEmpty()) {
			alerts = pendingWith(RECOVERY_ALERT);
		}
		late = lateNow;
		if (alerts != null) {
			changePending(alerts);
		}
		saveAndSend();
	}

	@Override
	void store(String pendingAlert) {
		// vacío a propósito: no hay nada que guardar, tras un reinicio se vuelve a
		// contar
	}
}
