package org.fuin.porelo.planner.store;

import java.net.URI;
import java.time.Instant;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * An issue as its repository's index and its head state it.
 *
 * @param id the issue's id, as its store or its tracker's adapter gives it
 * @param repository the name of the repository that holds it
 * @param title its title
 * @param state its state, one of the workflow's
 * @param size its size, if it has one yet
 * @param blockedBy the ids of the issues of the board it waits on
 * @param parent its parent's id, for a sub-issue
 * @param link where a person reads it on the forge, if known
 * @param text its whole text in the store's format, its title and head included; empty when its
 *     file is gone
 * @param worker who works it; a head that names none is worked by an agent
 * @param risk how much harm its change can do; a head that names none is ordinary, and a sub-issue
 *     is worked with the higher of its own and its parent's
 * @param estimate the minutes it is expected to take, if it was estimated
 * @param minutes the minutes its work took so far, if the store keeps them
 * @param tokens the new tokens its work spent so far, or null where the store keeps none or cannot
 *     read them
 * @param priority its priority, one of {@link Story#PRIORITIES}, or null when the store holds none
 *     or one outside them
 * @param warnings what the store could not read in it; its state may be none of the workflow's only
 *     with a warning about the state; a warning's correction stands only while no other of them
 *     holds the issue back
 * @param waitsOn the issues it waits on that the board does not hold, such as those of another
 *     repository; empty for a store that knows none
 * @param version its own stored edit basis, as its store keeps it; a value it takes from its parent
 *     issue, such as an inherited worker or risk, is not part of it
 * @param labels its labels on the tracker, in the store's order, each once: the topic labels and
 *     any label of the person's own; empty for a store that holds none
 * @param stateSince when the issue entered its state, or null when its store cannot tell: never a
 *     read time, a file time or a guess
 * @param created when the issue was made on its tracker, or null when its store cannot tell: never
 *     a read time or a guess
 * @param plan the text of its tracker's field {@code Plan}, which names the plan that holds it as
 *     {@code <host id>/<plan id>}, as read and never checked here; null when the field is empty, is
 *     missing from the project, or its store keeps no such field
 * @param names how its tracker names it beside its id: its sort key, its short name and the name a
 *     commit uses
 */
public record Issue(
        String id,
        String repository,
        String title,
        String state,
        @Nullable String size,
        List<String> blockedBy,
        @Nullable String parent,
        @Nullable URI link,
        String text,
        Worker worker,
        Risk risk,
        @Nullable Double estimate,
        @Nullable Double minutes,
        @Nullable Double tokens,
        @Nullable String priority,
        List<Warning> warnings,
        List<Wait> waitsOn,
        Version version,
        List<String> labels,
        @Nullable Instant stateSince,
        @Nullable Instant created,
        @Nullable String plan,
        ItemNames names) {

    /**
     * Checks the ids, the repository's name, the priority and the labels, copies the lists and
     * takes a blank plan for none.
     */
    public Issue {
        Ids.issue(id);
        labels = TopicLabels.checked(id, labels);
        Ids.name(repository);
        blockedBy = List.copyOf(blockedBy);
        blockedBy.forEach(Ids::issue);
        waitsOn = List.copyOf(waitsOn);
        if (parent != null) {
            Ids.issue(parent);
            if (parent.equals(id)) {
                throw new IllegalArgumentException("Issue " + id + " is its own parent");
            }
        }
        if (estimate != null && !(estimate >= 0 && Double.isFinite(estimate))) {
            throw new IllegalArgumentException("Issue " + id + " has no sound estimate");
        }
        if (minutes != null && !(minutes >= 0 && Double.isFinite(minutes))) {
            throw new IllegalArgumentException("Issue " + id + " has no sound minutes");
        }
        if (tokens != null && !(tokens >= 0 && Double.isFinite(tokens))) {
            throw new IllegalArgumentException("Issue " + id + " has no sound tokens");
        }
        if (priority != null && !Story.PRIORITIES.contains(priority)) {
            throw new IllegalArgumentException(
                    "The priority of " + id + " is none of " + Story.PRIORITIES);
        }
        warnings = Warning.offerable(warnings);
        if (plan != null && plan.isBlank()) {
            plan = null;
        }
    }

    /**
     * An issue whose store keeps no tokens, or cannot read them.
     *
     * @param id the id
     * @param repository the repository
     * @param title the title
     * @param state the state
     * @param size the size, or null
     * @param blockedBy the blockers
     * @param parent the parent, or null
     * @param link the link, or null
     * @param text the text
     * @param worker the worker
     * @param risk the risk
     * @param estimate the estimate, or null
     * @param minutes the minutes taken, or null
     * @param priority the priority, or null
     * @param warnings the warnings
     * @param waitsOn the waits outside the board
     * @param version the version
     * @param labels the labels
     * @param stateSince when it entered its state, or null
     * @param created when it was made on its tracker, or null
     * @param plan the text of its field {@code Plan}, or null
     * @param names how its tracker names it
     */
    public Issue(
            final String id,
            final String repository,
            final String title,
            final String state,
            final @Nullable String size,
            final List<String> blockedBy,
            final @Nullable String parent,
            final @Nullable URI link,
            final String text,
            final Worker worker,
            final Risk risk,
            final @Nullable Double estimate,
            final @Nullable Double minutes,
            final @Nullable String priority,
            final List<Warning> warnings,
            final List<Wait> waitsOn,
            final Version version,
            final List<String> labels,
            final @Nullable Instant stateSince,
            final @Nullable Instant created,
            final @Nullable String plan,
            final ItemNames names) {
        this(
                id,
                repository,
                title,
                state,
                size,
                blockedBy,
                parent,
                link,
                text,
                worker,
                risk,
                estimate,
                minutes,
                null,
                priority,
                warnings,
                waitsOn,
                version,
                labels,
                stateSince,
                created,
                plan,
                names);
    }

    /**
     * An issue of a store without a tracker, which knows it by its id alone.
     *
     * @param id the id
     * @param repository the repository
     * @param title the title
     * @param state the state
     * @param size the size, or null
     * @param blockedBy the blockers
     * @param parent the parent, or null
     * @param link the link, or null
     * @param text the text
     * @param worker the worker
     * @param risk the risk
     * @param estimate the estimate, or null
     * @param minutes the minutes taken, or null
     * @param priority the priority, or null
     * @param warnings the warnings
     * @param waitsOn the waits outside the board
     * @param version the version
     * @param labels the labels
     * @param stateSince when it entered its state, or null
     * @param created when it was made on its tracker, or null
     * @param plan the text of its field {@code Plan}, or null
     */
    public Issue(
            final String id,
            final String repository,
            final String title,
            final String state,
            final @Nullable String size,
            final List<String> blockedBy,
            final @Nullable String parent,
            final @Nullable URI link,
            final String text,
            final Worker worker,
            final Risk risk,
            final @Nullable Double estimate,
            final @Nullable Double minutes,
            final @Nullable String priority,
            final List<Warning> warnings,
            final List<Wait> waitsOn,
            final Version version,
            final List<String> labels,
            final @Nullable Instant stateSince,
            final @Nullable Instant created,
            final @Nullable String plan) {
        this(
                id,
                repository,
                title,
                state,
                size,
                blockedBy,
                parent,
                link,
                text,
                worker,
                risk,
                estimate,
                minutes,
                priority,
                warnings,
                waitsOn,
                version,
                labels,
                stateSince,
                created,
                plan,
                ItemNames.of(id));
    }

    /**
     * This item with the names its tracker's adapter gives it.
     *
     * @param given the names
     * @return the item
     */
    public Issue withNames(final ItemNames given) {
        return new Issue(
                id,
                repository,
                title,
                state,
                size,
                blockedBy,
                parent,
                link,
                text,
                worker,
                risk,
                estimate,
                minutes,
                tokens,
                priority,
                warnings,
                waitsOn,
                version,
                labels,
                stateSince,
                created,
                plan,
                given);
    }

    /**
     * The text that sorts it among its tracker's items, compared character by character.
     *
     * @return the sort key
     */
    public String sortKey() {
        return names.sortKey();
    }

    /**
     * The shortest name people of its tracker use inside the project, for showing alone.
     *
     * @return the short name
     */
    public String shortName() {
        return names.shortName();
    }

    /**
     * The name a commit uses so that the tracker finds it.
     *
     * @return the name, or null for a store without a tracker
     */
    public @Nullable String mention() {
        return names.mention();
    }

    /**
     * An issue whose store keeps no field {@code Plan}, or holds it empty.
     *
     * @param id the id
     * @param repository the repository
     * @param title the title
     * @param state the state
     * @param size the size, or null
     * @param blockedBy the blockers
     * @param parent the parent, or null
     * @param link the link, or null
     * @param text the text
     * @param worker the worker
     * @param risk the risk
     * @param estimate the estimate, or null
     * @param minutes the minutes taken, or null
     * @param priority the priority, or null
     * @param warnings the warnings
     * @param waitsOn the waits outside the board
     * @param version the version
     * @param labels the labels
     * @param stateSince when it entered its state, or null
     * @param created when it was made on its tracker, or null
     */
    public Issue(
            final String id,
            final String repository,
            final String title,
            final String state,
            final @Nullable String size,
            final List<String> blockedBy,
            final @Nullable String parent,
            final @Nullable URI link,
            final String text,
            final Worker worker,
            final Risk risk,
            final @Nullable Double estimate,
            final @Nullable Double minutes,
            final @Nullable String priority,
            final List<Warning> warnings,
            final List<Wait> waitsOn,
            final Version version,
            final List<String> labels,
            final @Nullable Instant stateSince,
            final @Nullable Instant created) {
        this(
                id,
                repository,
                title,
                state,
                size,
                blockedBy,
                parent,
                link,
                text,
                worker,
                risk,
                estimate,
                minutes,
                priority,
                warnings,
                waitsOn,
                version,
                labels,
                stateSince,
                created,
                null);
    }

    /**
     * An issue whose store cannot tell when it was made.
     *
     * @param id the id
     * @param repository the repository
     * @param title the title
     * @param state the state
     * @param size the size, or null
     * @param blockedBy the blockers
     * @param parent the parent, or null
     * @param link the link, or null
     * @param text the text
     * @param worker the worker
     * @param risk the risk
     * @param estimate the estimate, or null
     * @param minutes the minutes taken, or null
     * @param priority the priority, or null
     * @param warnings the warnings
     * @param waitsOn the waits outside the board
     * @param version the version
     * @param labels the labels
     * @param stateSince when it entered its state, or null
     */
    public Issue(
            final String id,
            final String repository,
            final String title,
            final String state,
            final @Nullable String size,
            final List<String> blockedBy,
            final @Nullable String parent,
            final @Nullable URI link,
            final String text,
            final Worker worker,
            final Risk risk,
            final @Nullable Double estimate,
            final @Nullable Double minutes,
            final @Nullable String priority,
            final List<Warning> warnings,
            final List<Wait> waitsOn,
            final Version version,
            final List<String> labels,
            final @Nullable Instant stateSince) {
        this(
                id,
                repository,
                title,
                state,
                size,
                blockedBy,
                parent,
                link,
                text,
                worker,
                risk,
                estimate,
                minutes,
                priority,
                warnings,
                waitsOn,
                version,
                labels,
                stateSince,
                null);
    }

    /**
     * An issue whose store cannot tell since when it stands in its state.
     *
     * @param id the id
     * @param repository the repository
     * @param title the title
     * @param state the state
     * @param size the size, or null
     * @param blockedBy the blockers
     * @param parent the parent, or null
     * @param link the link, or null
     * @param text the text
     * @param worker the worker
     * @param risk the risk
     * @param estimate the estimate, or null
     * @param minutes the minutes taken, or null
     * @param priority the priority, or null
     * @param warnings the warnings
     * @param waitsOn the waits outside the board
     * @param version the version
     * @param labels the labels
     */
    public Issue(
            final String id,
            final String repository,
            final String title,
            final String state,
            final @Nullable String size,
            final List<String> blockedBy,
            final @Nullable String parent,
            final @Nullable URI link,
            final String text,
            final Worker worker,
            final Risk risk,
            final @Nullable Double estimate,
            final @Nullable Double minutes,
            final @Nullable String priority,
            final List<Warning> warnings,
            final List<Wait> waitsOn,
            final Version version,
            final List<String> labels) {
        this(
                id,
                repository,
                title,
                state,
                size,
                blockedBy,
                parent,
                link,
                text,
                worker,
                risk,
                estimate,
                minutes,
                priority,
                warnings,
                waitsOn,
                version,
                labels,
                null);
    }

    /**
     * An issue without labels whose version is taken over its own stored values, for a store that
     * keeps no edit basis of its own.
     */
    public Issue(
            final String id,
            final String repository,
            final String title,
            final String state,
            final @Nullable String size,
            final List<String> blockedBy,
            final @Nullable String parent,
            final @Nullable URI link,
            final String text,
            final Worker worker,
            final Risk risk,
            final @Nullable Double estimate,
            final @Nullable Double minutes,
            final @Nullable String priority,
            final List<Warning> warnings,
            final List<Wait> waitsOn) {
        this(
                id,
                repository,
                title,
                state,
                size,
                blockedBy,
                parent,
                link,
                text,
                worker,
                risk,
                estimate,
                minutes,
                priority,
                warnings,
                waitsOn,
                List.of());
    }

    /**
     * An issue whose version is taken over its own stored values, its labels among them, for a
     * store that keeps no edit basis of its own; an issue without labels has the version it had
     * before labels were kept.
     *
     * @param id the issue's id
     * @param repository the name of the repository that holds it
     * @param title its title
     * @param state its state
     * @param size its size, if it has one yet
     * @param blockedBy the ids of the issues of the board it waits on
     * @param parent its parent's id, for a sub-issue
     * @param link where a person reads it on the forge, if known
     * @param text its whole text, title and head included
     * @param worker who works it
     * @param risk how much harm its change can do
     * @param estimate the minutes it is expected to take, if it was estimated
     * @param minutes the minutes its work took so far, if the store keeps them
     * @param priority its priority, or null
     * @param warnings what the store could not read in it
     * @param waitsOn the issues it waits on outside the board
     * @param labels its labels, in the store's order
     */
    public Issue(
            final String id,
            final String repository,
            final String title,
            final String state,
            final @Nullable String size,
            final List<String> blockedBy,
            final @Nullable String parent,
            final @Nullable URI link,
            final String text,
            final Worker worker,
            final Risk risk,
            final @Nullable Double estimate,
            final @Nullable Double minutes,
            final @Nullable String priority,
            final List<Warning> warnings,
            final List<Wait> waitsOn,
            final List<String> labels) {
        this(
                id,
                repository,
                title,
                state,
                size,
                blockedBy,
                parent,
                link,
                text,
                worker,
                risk,
                estimate,
                minutes,
                priority,
                warnings,
                waitsOn,
                labels.isEmpty()
                        ? Version.of(
                                "issue",
                                id,
                                repository,
                                title,
                                state,
                                size,
                                blockedBy,
                                parent,
                                link,
                                text,
                                worker,
                                risk,
                                estimate,
                                minutes,
                                priority)
                        : Version.of(
                                "issue",
                                id,
                                repository,
                                title,
                                state,
                                size,
                                blockedBy,
                                parent,
                                link,
                                text,
                                worker,
                                risk,
                                estimate,
                                minutes,
                                priority,
                                labels),
                labels);
    }

    /**
     * An issue without labels with the version its store gives.
     *
     * @param id the issue's id
     * @param repository the name of the repository that holds it
     * @param title its title
     * @param state its state
     * @param size its size, if it has one yet
     * @param blockedBy the ids of the issues of the board it waits on
     * @param parent its parent's id, for a sub-issue
     * @param link where a person reads it on the forge, if known
     * @param text its whole text, title and head included
     * @param worker who works it
     * @param risk how much harm its change can do
     * @param estimate the minutes it is expected to take, if it was estimated
     * @param minutes the minutes its work took so far, if the store keeps them
     * @param priority its priority, or null
     * @param warnings what the store could not read in it
     * @param waitsOn the issues it waits on outside the board
     * @param version its own stored edit basis
     */
    public Issue(
            final String id,
            final String repository,
            final String title,
            final String state,
            final @Nullable String size,
            final List<String> blockedBy,
            final @Nullable String parent,
            final @Nullable URI link,
            final String text,
            final Worker worker,
            final Risk risk,
            final @Nullable Double estimate,
            final @Nullable Double minutes,
            final @Nullable String priority,
            final List<Warning> warnings,
            final List<Wait> waitsOn,
            final Version version) {
        this(
                id,
                repository,
                title,
                state,
                size,
                blockedBy,
                parent,
                link,
                text,
                worker,
                risk,
                estimate,
                minutes,
                priority,
                warnings,
                waitsOn,
                version,
                List.of());
    }

    /**
     * Whether its tracker has it closed while its state is an open one, as its warning says: no
     * work starts on it, and a move sets it right.
     *
     * @return true when it carries {@link Warning#CLOSED_UNDER_OPEN_STATE}
     */
    public boolean closedOnTracker() {
        return Warning.has(warnings, Warning.CLOSED_UNDER_OPEN_STATE);
    }

    /**
     * Whether its tracker's open or closed state disagrees with its state, either way, so a move
     * into the state it shows still has something to write.
     *
     * @return true when it carries {@link Warning#CLOSED_UNDER_OPEN_STATE} or {@link
     *     Warning#OPEN_UNDER_CLOSED_STATE}
     */
    public boolean disagreesWithTracker() {
        return closedOnTracker() || Warning.has(warnings, Warning.OPEN_UNDER_CLOSED_STATE);
    }

    /**
     * This issue with another version, as its store reads it.
     *
     * @param version its own stored edit basis
     * @return the issue with that version
     */
    public Issue withVersion(final Version version) {
        return new Issue(
                id,
                repository,
                title,
                state,
                size,
                blockedBy,
                parent,
                link,
                text,
                worker,
                risk,
                estimate,
                minutes,
                tokens,
                priority,
                warnings,
                waitsOn,
                version,
                labels,
                stateSince,
                created,
                plan,
                names);
    }

    /**
     * This issue in another state, as a move to it leaves it.
     *
     * @param state its state
     * @return the issue
     */
    public Issue withState(final String state) {
        return new Issue(
                id,
                repository,
                title,
                state,
                size,
                blockedBy,
                parent,
                link,
                text,
                worker,
                risk,
                estimate,
                minutes,
                tokens,
                priority,
                warnings,
                waitsOn,
                version,
                labels,
                null,
                created,
                plan,
                names);
    }

    /**
     * This issue with the new tokens its work spent given.
     *
     * @param spent the new tokens, or null where they are unknown
     * @return the issue with them
     */
    public Issue withTokens(final @Nullable Double spent) {
        return new Issue(
                id,
                repository,
                title,
                state,
                size,
                blockedBy,
                parent,
                link,
                text,
                worker,
                risk,
                estimate,
                minutes,
                spent,
                priority,
                warnings,
                waitsOn,
                version,
                labels,
                stateSince,
                created,
                plan,
                names);
    }

    /**
     * This issue with since when it stands in its state given.
     *
     * @param since when it entered its state, or null when it cannot be told
     * @return the issue
     */
    public Issue withStateSince(final @Nullable Instant since) {
        return new Issue(
                id,
                repository,
                title,
                state,
                size,
                blockedBy,
                parent,
                link,
                text,
                worker,
                risk,
                estimate,
                minutes,
                tokens,
                priority,
                warnings,
                waitsOn,
                version,
                labels,
                since,
                created,
                plan,
                names);
    }

    /**
     * This issue with when it was made on its tracker given.
     *
     * @param made when it was made, or null when it cannot be told
     * @return the issue
     */
    public Issue withCreated(final @Nullable Instant made) {
        return new Issue(
                id,
                repository,
                title,
                state,
                size,
                blockedBy,
                parent,
                link,
                text,
                worker,
                risk,
                estimate,
                minutes,
                tokens,
                priority,
                warnings,
                waitsOn,
                version,
                labels,
                stateSince,
                made,
                plan,
                names);
    }

    /**
     * This issue with the text of its field {@code Plan}, as its store reads it; every other part
     * stays, its version among them.
     *
     * @param plan the field's text, or null when it is empty
     * @return the issue
     */
    public Issue withPlan(final @Nullable String plan) {
        return new Issue(
                id,
                repository,
                title,
                state,
                size,
                blockedBy,
                parent,
                link,
                text,
                worker,
                risk,
                estimate,
                minutes,
                tokens,
                priority,
                warnings,
                waitsOn,
                version,
                labels,
                stateSince,
                created,
                plan,
                names);
    }

    /**
     * An issue read from a file that holds no version of its own: the version is taken over its
     * stored values, as for a store that keeps no edit basis.
     *
     * @param id the id
     * @param repository the repository
     * @param title the title
     * @param state the state
     * @param size the size, or null
     * @param blockedBy the blockers
     * @param parent the parent, or null
     * @param link the link, or null
     * @param text the text
     * @param worker the worker
     * @param risk the risk
     * @param estimate the estimate, or null
     * @param minutes the minutes taken, or null
     * @param priority the priority, or null
     * @param warnings the warnings
     * @param waitsOn the waits outside the board
     * @param stateSince since when it stands in its state, or null
     * @return the issue
     */
    public static Issue read(
            final String id,
            final String repository,
            final String title,
            final String state,
            final @Nullable String size,
            final List<String> blockedBy,
            final @Nullable String parent,
            final @Nullable URI link,
            final String text,
            final Worker worker,
            final Risk risk,
            final @Nullable Double estimate,
            final @Nullable Double minutes,
            final @Nullable String priority,
            final List<Warning> warnings,
            final List<Wait> waitsOn,
            final @Nullable Instant stateSince) {
        return new Issue(
                        id,
                        repository,
                        title,
                        state,
                        size,
                        blockedBy,
                        parent,
                        link,
                        text,
                        worker,
                        risk,
                        estimate,
                        minutes,
                        priority,
                        warnings,
                        waitsOn)
                .withStateSince(stateSince);
    }

    /**
     * This issue with another priority.
     *
     * @param priority its priority
     * @return the issue
     */
    public Issue withPriority(final String priority) {
        return new Issue(
                id,
                repository,
                title,
                state,
                size,
                blockedBy,
                parent,
                link,
                text,
                worker,
                risk,
                estimate,
                minutes,
                tokens,
                priority,
                warnings,
                waitsOn,
                version,
                labels,
                stateSince,
                created,
                plan,
                names);
    }

    /**
     * This issue with other warnings.
     *
     * @param warnings its warnings
     * @return the issue
     */
    public Issue withWarnings(final List<Warning> warnings) {
        return new Issue(
                id,
                repository,
                title,
                state,
                size,
                blockedBy,
                parent,
                link,
                text,
                worker,
                risk,
                estimate,
                minutes,
                tokens,
                priority,
                warnings,
                waitsOn,
                version,
                labels,
                stateSince,
                created,
                plan,
                names);
    }

    /**
     * This issue worked by another worker with another risk, as a sub-issue is worked as its
     * parent; every other part, its priority, warnings and waits among them, stays.
     *
     * @param worker who works it
     * @param risk how much harm its change can do
     * @return the issue
     */
    public Issue withWorkerAndRisk(final Worker worker, final Risk risk) {
        return new Issue(
                id,
                repository,
                title,
                state,
                size,
                blockedBy,
                parent,
                link,
                text,
                worker,
                risk,
                estimate,
                minutes,
                tokens,
                priority,
                warnings,
                waitsOn,
                version,
                labels,
                stateSince,
                created,
                plan,
                names);
    }

    /**
     * This issue with other blockers on the board.
     *
     * @param blockers the ids of the issues that block it
     * @return the issue
     */
    public Issue withBlockedBy(final List<String> blockers) {
        return new Issue(
                id,
                repository,
                title,
                state,
                size,
                blockers,
                parent,
                link,
                text,
                worker,
                risk,
                estimate,
                minutes,
                tokens,
                priority,
                warnings,
                waitsOn,
                version,
                labels,
                stateSince,
                created,
                plan,
                names);
    }

    /**
     * This issue waiting on other issues outside the board.
     *
     * @param waits what it waits on outside the board
     * @return the issue
     */
    public Issue withWaits(final List<Wait> waits) {
        return new Issue(
                id,
                repository,
                title,
                state,
                size,
                blockedBy,
                parent,
                link,
                text,
                worker,
                risk,
                estimate,
                minutes,
                tokens,
                priority,
                warnings,
                waits,
                version,
                labels,
                stateSince,
                created,
                plan,
                names);
    }

    /**
     * This issue carrying other labels, its version as it was.
     *
     * @param labels its labels, in the store's order
     * @return the issue
     */
    public Issue withLabels(final List<String> labels) {
        return new Issue(
                id,
                repository,
                title,
                state,
                size,
                blockedBy,
                parent,
                link,
                text,
                worker,
                risk,
                estimate,
                minutes,
                tokens,
                priority,
                warnings,
                waitsOn,
                version,
                labels,
                stateSince,
                created,
                plan,
                names);
    }

    /**
     * An issue without a priority.
     *
     * @param id the issue's id
     * @param repository the name of the repository that holds it
     * @param title its title
     * @param state its state
     * @param size its size, if it has one yet
     * @param blockedBy the ids of the issues of the board it waits on
     * @param parent its parent's id, for a sub-issue
     * @param link where a person reads it on the forge, if known
     * @param text its whole text, title and head included
     * @param worker who works it
     * @param risk how much harm its change can do
     * @param estimate the minutes it is expected to take, if it was estimated
     * @param minutes the minutes its work took so far, if the store keeps them
     */
    public Issue(
            final String id,
            final String repository,
            final String title,
            final String state,
            final @Nullable String size,
            final List<String> blockedBy,
            final @Nullable String parent,
            final @Nullable URI link,
            final String text,
            final Worker worker,
            final Risk risk,
            final @Nullable Double estimate,
            final @Nullable Double minutes) {
        this(
                id,
                repository,
                title,
                state,
                size,
                blockedBy,
                parent,
                link,
                text,
                worker,
                risk,
                estimate,
                minutes,
                null,
                List.of(),
                List.of());
    }

    /**
     * An issue without figures and priority: no estimate, no minutes and no priority kept.
     *
     * @param id the issue's id
     * @param repository the name of the repository that holds it
     * @param title its title
     * @param state its state
     * @param size its size, if it has one yet
     * @param blockedBy the ids of the issues it waits on
     * @param parent its parent's id, for a sub-issue
     * @param link where a person reads it on the forge, if known
     * @param text its whole text, title and head included
     * @param worker who works it
     * @param risk how much harm its change can do
     */
    public Issue(
            final String id,
            final String repository,
            final String title,
            final String state,
            final @Nullable String size,
            final List<String> blockedBy,
            final @Nullable String parent,
            final @Nullable URI link,
            final String text,
            final Worker worker,
            final Risk risk) {
        this(
                id,
                repository,
                title,
                state,
                size,
                blockedBy,
                parent,
                link,
                text,
                worker,
                risk,
                null,
                null);
    }

    /**
     * An issue whose head names neither worker nor risk, so an agent works it as an ordinary one.
     *
     * @param id the issue's id
     * @param repository the name of the repository that holds it
     * @param title its title
     * @param state its state
     * @param size its size, if it has one yet
     * @param blockedBy the ids of the issues it waits on
     * @param parent its parent's id, for a sub-issue
     * @param link where a person reads it on the forge, if known
     * @param text its whole text, title and head included
     */
    public Issue(
            final String id,
            final String repository,
            final String title,
            final String state,
            final @Nullable String size,
            final List<String> blockedBy,
            final @Nullable String parent,
            final @Nullable URI link,
            final String text) {
        this(
                id,
                repository,
                title,
                state,
                size,
                blockedBy,
                parent,
                link,
                text,
                Worker.AGENT,
                Risk.ORDINARY);
    }
}
