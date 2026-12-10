package org.fuin.porelo.planner.core.plan;

import java.time.Instant;

/**
 * What the plan promised a story when it joined the running plan, frozen then.
 *
 * @param at when the story joined
 * @param end the end the story was planned for then
 */
public record Baseline(Instant at, Instant end) {}
