package org.fuin.porelo.planner.store;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * One change of one item, judged on that item's version and on the items its rule read: the {@link
 * Basis} holds the versions the change was judged on, the target's among them, and the {@link
 * Recheck} the read set its rule checks again before the write. A create has no target version yet,
 * and a comment, a run's figures and a repository's labels carry none; each command is named by its
 * own id, which is what keeps a comment from being written twice.
 */
public sealed interface Command
        permits Command.Write,
                Command.SetFields,
                Command.SetText,
                Command.SetBlockers,
                Command.SetStoryIssues,
                Command.SaveResult,
                Command.CorrectLabels,
                Command.Create,
                Command.Comment,
                Command.AddFigures {

    /**
     * Answers the command's own id.
     *
     * @return the id, unique within its group
     */
    String id();

    /**
     * Answers the versions the command was judged on.
     *
     * @return the target's version and those of the items its rule read
     */
    Basis basis();

    /**
     * Answers the read set its rule checks again right before the write.
     *
     * @return the recheck, {@link Recheck#none()} for a command whose rule reads nothing else
     */
    Recheck recheck();

    /**
     * An issue's or a story's state, worker, priority or reason, as one item's part of {@link
     * Writes}.
     *
     * @param id the command's id
     * @param target the issue or story written
     * @param writes what is written, naming the target alone
     * @param basis the versions judged on
     * @param recheck the read set checked again
     */
    record Write(String id, String target, Writes writes, Basis basis, Recheck recheck)
            implements Command {

        /** Refuses writes that name another item than the target, or none. */
        public Write {
            named(id);
            Ids.issue(target);
            if (!writes.targets().equals(Set.of(target))) {
                throw new IllegalArgumentException("A write command writes its target alone.");
            }
        }
    }

    /**
     * An issue's fields.
     *
     * @param id the command's id
     * @param issue the issue
     * @param fields the fields set
     * @param basis the versions judged on
     * @param recheck the read set checked again
     */
    record SetFields(String id, String issue, Fields fields, Basis basis, Recheck recheck)
            implements Command {

        /** Checks the ids. */
        public SetFields {
            named(id);
            Ids.issue(issue);
        }
    }

    /**
     * An issue's or a story's title or text.
     *
     * @param id the command's id
     * @param item the issue or story
     * @param edit the edit
     * @param basis the versions judged on
     * @param recheck the read set checked again
     */
    record SetText(String id, String item, TextEdit edit, Basis basis, Recheck recheck)
            implements Command {

        /** Checks the ids. */
        public SetText {
            named(id);
            Ids.issue(item);
        }
    }

    /**
     * The issues an issue is blocked by.
     *
     * @param id the command's id
     * @param issue the issue
     * @param blockedBy its blockers, all of them
     * @param basis the versions judged on
     * @param recheck the read set checked again
     */
    record SetBlockers(
            String id, String issue, List<String> blockedBy, Basis basis, Recheck recheck)
            implements Command {

        /** Checks the ids and copies the blockers. */
        public SetBlockers {
            named(id);
            Ids.issue(issue);
            blockedBy = List.copyOf(blockedBy);
        }
    }

    /**
     * A story's issues.
     *
     * @param id the command's id
     * @param story the story
     * @param issues its issues, all of them, in order
     * @param basis the versions judged on
     * @param recheck the read set checked again
     */
    record SetStoryIssues(
            String id, String story, List<String> issues, Basis basis, Recheck recheck)
            implements Command {

        /** Checks the ids and copies the issues. */
        public SetStoryIssues {
            named(id);
            Ids.story(story);
            issues = List.copyOf(issues);
        }
    }

    /**
     * What a stage handed back for one issue: its new state with its size, its estimate and the
     * text to lay in, or a readiness check's verdict. How it is laid into the issue is the store's
     * knowledge. One sent again finds what an earlier try wrote and writes the rest alone.
     *
     * @param id the command's id
     * @param issue the issue
     * @param result the stage's result, of this issue alone
     * @param stage the stage with the key that keeps it once, or null when none is known
     * @param basis the version of the issue the result was judged on
     * @param recheck the read set checked again
     * @param stood how the parts the result writes over stood when it was first judged, as {@link
     *     PlanningStore#stood} tells them; one a person wrote since refuses the command
     */
    record SaveResult(
            String id,
            String issue,
            StageResult result,
            @Nullable StageEntry stage,
            Basis basis,
            Recheck recheck,
            Map<String, String> stood)
            implements Command {

        /** Checks the ids and refuses a result of any other issue. */
        public SaveResult {
            named(id);
            Ids.issue(issue);
            if (!result.ids().equals(List.of(issue))) {
                throw new IllegalArgumentException("A result's command saves its issue alone.");
            }
            stood = Map.copyOf(stood);
        }

        /**
         * A result of which nobody knows how the parts it writes over stood.
         *
         * @param id the command's id
         * @param issue the issue
         * @param result the stage's result, of this issue alone
         * @param stage the stage, or null
         * @param basis the version of the issue the result was judged on
         * @param recheck the read set checked again
         */
        public SaveResult(
                final String id,
                final String issue,
                final StageResult result,
                final @Nullable StageEntry stage,
                final Basis basis,
                final Recheck recheck) {
            this(id, issue, result, stage, basis, recheck, Map.of());
        }
    }

    /**
     * The calls on one repository's labels, which carry no item's version: the calls tell the
     * labels they were worked out from, so the rule compares them with the labels read afresh.
     *
     * @param id the command's id
     * @param repository the repository's name
     * @param calls the calls, in order
     * @param recheck the rule checked on the repository's labels read right before the calls
     */
    record CorrectLabels(
            String id, String repository, List<RepositoryWarning.Call> calls, Recheck recheck)
            implements Command {

        /** Checks the id and the name and copies the calls. */
        public CorrectLabels {
            named(id);
            Ids.name(repository);
            calls = List.copyOf(calls);
        }

        /**
         * The calls under the one rule every send of them keeps: no call is left to make that was
         * not among them, so one made before may be made again and none is made over a label
         * somebody changed since.
         *
         * @param id the command's id
         * @param repository the repository's name
         * @param calls the calls, in order
         */
        public CorrectLabels(
                final String id,
                final String repository,
                final List<RepositoryWarning.Call> calls) {
            this(id, repository, calls, noOther(repository, List.copyOf(calls)));
        }

        /**
         * This correction with only those of its calls that are still to be made, in their order.
         *
         * @param missing the calls the repository's labels as read now still lack
         * @return the correction, without a call when none of its own is missing
         */
        public CorrectLabels only(final List<RepositoryWarning.Call> missing) {
            return new CorrectLabels(
                    id, repository, calls.stream().filter(missing::contains).toList(), recheck);
        }

        private static Recheck noOther(
                final String repository, final List<RepositoryWarning.Call> calls) {
            return new Recheck(
                    Set.of(Recheck.Need.LABELS),
                    Set.of(repository),
                    dependencies -> {
                        final List<RepositoryWarning.Call> now =
                                dependencies
                                        .board()
                                        .repositoryWarning(
                                                repository, RepositoryWarning.TOPIC_LABELS)
                                        .map(RepositoryWarning::calls)
                                        .orElse(List.of());
                        if (!calls.containsAll(now)) {
                            throw new StoreException.Changed(List.of(repository));
                        }
                    });
        }

        @Override
        public Basis basis() {
            return Basis.none();
        }
    }

    /**
     * An issue appended to, which carries no version: written once by its command's id.
     *
     * @param id the command's id
     * @param issue the issue
     * @param text the comment
     */
    record Comment(String id, String issue, String text) implements Command {

        /** Checks the ids. */
        public Comment {
            named(id);
            Ids.issue(issue);
        }

        @Override
        public Basis basis() {
            return Basis.none();
        }

        @Override
        public Recheck recheck() {
            return Recheck.none();
        }
    }

    /**
     * What one run of a task took, added to an issue it worked. It carries no version: a figure is
     * added to whatever stands, and the issue itself keeps what was added, so one sent again adds
     * nothing twice and finishes what an earlier try left out. A group holds at most one for an
     * issue.
     *
     * @param id the command's id
     * @param issue the issue
     * @param figures what the run took of it
     */
    record AddFigures(String id, String issue, RunFigures figures) implements Command {

        /** Checks the ids. */
        public AddFigures {
            named(id);
            Ids.issue(issue);
        }

        @Override
        public Basis basis() {
            return Basis.none();
        }

        @Override
        public Recheck recheck() {
            return Recheck.none();
        }
    }

    /**
     * A new item, which has no version yet: the command carries the versions of the items its rule
     * read, and its outcome names what was made.
     */
    sealed interface Create extends Command
            permits Command.CreateIssue,
                    Command.CreateIdea,
                    Command.CreateStory,
                    Command.AddUnlisted {

        /** The begin of an earlier try that is not known. */
        Instant UNKNOWN = Instant.EPOCH;

        /**
         * A creation that takes what an earlier try of it made since the time given.
         *
         * @param create the creation
         * @param since when the earliest such try began, null for none
         * @return the creation, as it is for one that makes no item anew
         */
        static Command since(final Command create, final @Nullable Instant since) {
            return switch (create) {
                case CreateIssue one ->
                        new CreateIssue(one.id(), one.issue(), one.basis(), one.recheck(), since);
                case CreateIdea one ->
                        new CreateIdea(one.id(), one.idea(), one.basis(), one.recheck(), since);
                case CreateStory one ->
                        new CreateStory(one.id(), one.story(), one.basis(), one.recheck(), since);
                default -> create;
            };
        }
    }

    /**
     * A new issue.
     *
     * @param id the command's id
     * @param issue what the owner account wrote
     * @param basis the versions of what its rule read, the story it goes under among them
     * @param recheck the read set checked again
     * @param since when the earliest earlier try of it that may have made something began, less
     *     what the clocks may differ by; null for none, {@link Create#UNKNOWN} when that is not
     *     known
     */
    record CreateIssue(
            String id, NewIssue issue, Basis basis, Recheck recheck, @Nullable Instant since)
            implements Create {

        /** Checks the id. */
        public CreateIssue {
            named(id);
        }

        /**
         * A creation no earlier try of was sent.
         *
         * @param id the command's id
         * @param issue what is made
         * @param basis the versions of what its rule read
         * @param recheck the read set checked again
         */
        public CreateIssue(
                final String id, final NewIssue issue, final Basis basis, final Recheck recheck) {
            this(id, issue, basis, recheck, null);
        }
    }

    /**
     * A new idea, a story with its issues.
     *
     * @param id the command's id
     * @param idea the idea
     * @param basis the versions of what its rule read
     * @param recheck the read set checked again
     * @param since when the earliest earlier try of it that may have made something began, less
     *     what the clocks may differ by; null for none, {@link Create#UNKNOWN} when that is not
     *     known
     */
    record CreateIdea(
            String id, NewIdea idea, Basis basis, Recheck recheck, @Nullable Instant since)
            implements Create {

        /** Checks the id. */
        public CreateIdea {
            named(id);
        }

        /**
         * A creation no earlier try of was sent.
         *
         * @param id the command's id
         * @param idea what is made
         * @param basis the versions of what its rule read
         * @param recheck the read set checked again
         */
        public CreateIdea(
                final String id, final NewIdea idea, final Basis basis, final Recheck recheck) {
            this(id, idea, basis, recheck, null);
        }
    }

    /**
     * A new story over issues that stand.
     *
     * @param id the command's id
     * @param story the story
     * @param basis the versions of what its rule read, the issues it takes among them
     * @param recheck the read set checked again
     * @param since when the earliest earlier try of it that may have made something began, less
     *     what the clocks may differ by; null for none, {@link Create#UNKNOWN} when that is not
     *     known
     */
    record CreateStory(
            String id, StoryFromIssues story, Basis basis, Recheck recheck, @Nullable Instant since)
            implements Create {

        /** Checks the id. */
        public CreateStory {
            named(id);
        }

        /**
         * A creation no earlier try of was sent.
         *
         * @param id the command's id
         * @param story what is made
         * @param basis the versions of what its rule read
         * @param recheck the read set checked again
         */
        public CreateStory(
                final String id,
                final StoryFromIssues story,
                final Basis basis,
                final Recheck recheck) {
            this(id, story, basis, recheck, null);
        }
    }

    /**
     * An issue from outside the project, added to it.
     *
     * @param id the command's id
     * @param issue the issue
     * @param basis the versions judged on
     * @param recheck the read set checked again
     */
    record AddUnlisted(String id, String issue, Basis basis, Recheck recheck) implements Create {

        /** Checks the ids. */
        public AddUnlisted {
            named(id);
            Ids.issue(issue);
        }
    }

    /**
     * Refuses a blank command id.
     *
     * @param id the id
     */
    private static void named(final String id) {
        if (id.isBlank()) {
            throw new IllegalArgumentException("A command is named by an id.");
        }
    }
}
