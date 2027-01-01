package dev.luisbretones.vigia.config;

import java.util.List;
import java.util.Map;

import dev.luisbretones.vigia.api.TokenHash;
import dev.luisbretones.vigia.job.JobDefinition;

/**
 * Lo que declara el YAML: los checks, los trabajos y el hash del token de cada
 * trabajo, por su id.
 */
public record VigiaConfig(List<CheckDefinition> checks, List<JobDefinition> jobs, Map<String, TokenHash> tokens) {
}
