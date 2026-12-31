package dev.luisbretones.vigia.job;

import java.util.Map;

/** Estado de cada trabajo. */
public interface JobStateStore {

	Map<String, JobState> loadAll();

	void save(String jobId, JobState state);
}
