package org.fuin.porelo.planner.core;

import java.util.function.Function;

/** The parts of a run, which reach one another through here. */
final class RunParts {

    final StartOrders orders;
    final ReportIntake intake;
    final ReadingPlaces places;
    final RunSaves saves;

    RunParts(
            final Function<RunParts, StartOrders> orders,
            final Function<RunParts, ReportIntake> intake,
            final Function<RunParts, ReadingPlaces> places,
            final Function<RunParts, RunSaves> saves) {
        this.orders = orders.apply(this);
        this.intake = intake.apply(this);
        this.places = places.apply(this);
        this.saves = saves.apply(this);
    }
}
