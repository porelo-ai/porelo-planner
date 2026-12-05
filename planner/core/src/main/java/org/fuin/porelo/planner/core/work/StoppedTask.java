package org.fuin.porelo.planner.core.work;

/**
 * A task at work a confirmed save of moves stopped the run of.
 *
 * @param task the task's name
 * @param container the container it runs in
 */
public record StoppedTask(String task, String container) {}
