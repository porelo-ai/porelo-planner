package org.fuin.porelo.planner.core.work;

/**
 * One issue's reason a Start answers with a new run in place of the run named, as the person saw
 * it.
 *
 * @param issue the issue
 * @param reason its reason
 * @param run the run the person saw
 */
public record PassOver(String issue, String reason, String run) {}
