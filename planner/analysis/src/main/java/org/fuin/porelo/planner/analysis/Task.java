package org.fuin.porelo.planner.analysis;

/**
 * An agent's task, as the window names it.
 *
 * @param machine the machine it runs on
 * @param project the project it runs in
 * @param name the task's name
 */
public record Task(String machine, String project, String name) {}
