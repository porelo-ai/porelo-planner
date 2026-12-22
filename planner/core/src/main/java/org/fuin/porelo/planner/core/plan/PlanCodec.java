package org.fuin.porelo.planner.core.plan;

/** Writes and reads a plan's events and its file; the core knows no JSON. */
public interface PlanCodec {

    /**
     * An event as its line: one JSON object that starts with its revision.
     *
     * @param event the event
     * @return the line, at most {@link org.fuin.porelo.planner.store.PlanStore#MOST_EVENT} bytes
     * @throws IllegalArgumentException when the line would be longer
     */
    String line(PlanEvent event);

    /**
     * An event read from its line.
     *
     * @param line the line
     * @return the event
     * @throws IllegalArgumentException when it is no event
     */
    PlanEvent event(String line);

    /**
     * The plan's file as bytes.
     *
     * @param file the file
     * @return its bytes
     */
    byte[] file(PlanFile file);

    /**
     * How long a variant is as the plan's file writes it.
     *
     * @param variant the variant
     * @return its bytes
     */
    int size(PlanVariant variant);

    /**
     * The plan's file read from its bytes.
     *
     * @param bytes the bytes
     * @return the file
     * @throws IllegalArgumentException when they hold no plan's file
     */
    PlanFile file(byte[] bytes);
}
