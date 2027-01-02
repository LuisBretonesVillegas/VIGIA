package dev.luisbretones.vigia.api;

import java.util.function.Supplier;

/** {@code GET /metrics}: con qué token se lee y de dónde sale el texto. */
public record MetricsEndpoint(TokenHash token, Supplier<String> text) {
}
