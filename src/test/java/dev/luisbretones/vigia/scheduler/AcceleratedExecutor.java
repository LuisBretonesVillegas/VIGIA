package dev.luisbretones.vigia.scheduler;

import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Un executor real que repite cada 20 ms, para no esperar los 30 s. */
final class AcceleratedExecutor extends ScheduledThreadPoolExecutor {

	AcceleratedExecutor() {
		super(1);
	}

	@Override
	public ScheduledFuture<?> scheduleWithFixedDelay(Runnable command, long initialDelay, long delay, TimeUnit unit) {
		return super.scheduleWithFixedDelay(command, 0, 20, TimeUnit.MILLISECONDS);
	}
}
