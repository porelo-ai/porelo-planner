package org.fuin.porelo.planner.core.work;

import org.fuin.porelo.planner.core.WorkOrder;

/** The immutable arguments and identity offered to the window. */
public record Offered(String offer, WorkOrder.Task task) {}
