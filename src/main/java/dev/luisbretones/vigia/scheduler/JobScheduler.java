package dev.luisbretones.vigia.scheduler;

import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import dev.luisbretones.vigia.alert.AlertNotifier;
import dev.luisbretones.vigia.job.RetirementStore;

/** Programa lo que vigila a los trabajos. */
public final class JobScheduler {

	private static final int INTERVAL_SECONDS = 60;

	private final AlertNotifier notifier;
	private final ScheduledExecutorService executor;

	public JobScheduler(AlertNotifier notifier, ScheduledExecutorService executor) {
		this.notifier = notifier;
		this.executor = executor;
	}

	public void start(RetirementStore store) {
		executor.scheduleWithFixedDelay(new RetirementTask(store, notifier), 0, INTERVAL_SECONDS, TimeUnit.SECONDS);
	}

	public void stop() {
		executor.shutdownNow();
	}
}
