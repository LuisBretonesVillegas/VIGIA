package dev.luisbretones.vigia.config;

import java.util.List;

import dev.luisbretones.vigia.job.JobDefinition;

/** Lo que declara el YAML: los checks y los trabajos. */
public record VigiaConfig(List<CheckDefinition> checks, List<JobDefinition> jobs) {
}
