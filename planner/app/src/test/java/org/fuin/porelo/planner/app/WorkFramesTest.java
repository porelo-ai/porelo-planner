package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.SortedMap;
import java.util.TreeMap;
import org.fuin.porelo.contracts.planner.Installation;
import org.fuin.porelo.contracts.planner.IssueWork;
import org.fuin.porelo.contracts.planner.PlanWork;
import org.fuin.porelo.contracts.planner.StoryWork;
import org.fuin.porelo.contracts.planner.WorkFrame;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/** What one connection is told of the runs, against what it was told before. */
class WorkFramesTest {

    private static final Installation READY = new Installation(Installation.KindWords.READY, null);

    private static final PlanWork RUN = (PlanWork) SerializationCheck.sample(PlanWork.class);

    private final List<WorkFrame> sent = new ArrayList<>();

    private final WorkFrames frames = new WorkFrames();

    private static final String RULES = "a".repeat(64);

    private boolean broken;

    /** Keeps each event's data, or fails as a connection that is gone does. */
    private final SseEmitter emitter =
            new SseEmitter(0L) {
                @Override
                public void send(final SseEventBuilder event) throws IOException {
                    if (broken) {
                        throw new IOException("gone");
                    }
                    event.build().stream()
                            .map(DataWithMediaType::getData)
                            .filter(WorkFrame.class::isInstance)
                            .map(WorkFrame.class::cast)
                            .forEach(sent::add);
                }
            };

    // Harm: a change names work that stayed, or not the work that went, so a reader that lays the
    // frames on each other holds other runs than the planner.
    @Test
    void theFirstFrameIsWholeAndEachLaterOneNamesOnlyWhatChangedAndWhatWent() throws IOException {
        send(read("r1", 1, facts(List.of("ST1"), at("AA1", true), at("BB1", true)), "p1"));
        send(read("r1", 2, facts(List.of(), at("AA1", false), at("CC1", true)), "p1"));

        assertThat(sent.getFirst())
                .isEqualTo(
                        new WorkFrame(
                                0L,
                                "r1",
                                1L,
                                null,
                                List.of(new StoryWork("ST1", RUN, List.of())),
                                null,
                                List.of(at("AA1", true), at("BB1", true)),
                                null,
                                "p1",
                                READY,
                                RULES));
        assertThat(sent.getLast())
                .isEqualTo(
                        new WorkFrame(
                                1L,
                                "r1",
                                2L,
                                null,
                                null,
                                List.of("ST1"),
                                List.of(at("AA1", false), at("CC1", true)),
                                List.of("BB1"),
                                null,
                                null,
                                null));
    }

    // Harm: a board that moved on leaves its reader waiting for the work of its revision, or a
    // generation that changed nothing wakes every window.
    @Test
    void aNewRevisionIsToldWithNothingElseAndANewGenerationAloneIsNotTold() throws IOException {
        final WorkFacts facts = facts(List.of("ST1"), at("AA1", true));
        send(read("r1", 1, facts, null));

        assertThat(frames.send(emitter, read("r1", 2, facts, null)))
                .as("a generation alone")
                .isFalse();
        send(read("r2", 2, facts, null));

        assertThat(sent.getLast())
                .isEqualTo(
                        new WorkFrame(
                                1L, "r2", 2L, null, null, null, null, null, null, null, null));
    }

    // Harm: a reader keeps the plan that is over, since an absent member leaves it as it was.
    @Test
    void aPlanThatRunsNoMoreIsToldByAWholeFrame() throws IOException {
        final WorkFacts facts = facts(List.of("ST1"), at("AA1", true));
        send(read("r1", 1, facts, "p1"));
        send(read("r1", 2, facts, "p2"));
        send(read("r1", 3, facts, null));

        assertThat(sent.get(1).frame()).as("another plan is a change").isEqualTo(1L);
        assertThat(sent.get(1).plan()).isEqualTo("p2");
        assertThat(sent.getLast().frame()).as("no plan goes whole").isZero();
        assertThat(sent.getLast().plan()).isNull();
        assertThat(sent.getLast().stories()).as("with every run again").hasSize(1);
    }

    // Harm: work that could not be read shows as none, or stays gone once it can be read again.
    @Test
    void anUnreadableRecordIsToldWithoutListsAndTheNextReadGoesWhole() throws IOException {
        final WorkFacts facts = facts(List.of("ST1"), at("AA1", true));
        send(read("r1", 1, facts, "p1"));
        final WorkFrames.Read unread =
                new WorkFrames.Read(
                        "r1", null, "The record is closed.", WorkFacts.NONE, null, READY, RULES);
        send(unread);
        assertThat(frames.send(emitter, unread)).as("the same refusal again").isFalse();
        send(read("r1", 1, facts, "p1"));

        assertThat(sent.get(1))
                .isEqualTo(
                        new WorkFrame(
                                0L,
                                "r1",
                                null,
                                "The record is closed.",
                                null,
                                null,
                                null,
                                null,
                                null,
                                READY,
                                RULES));
        assertThat(sent.getLast()).as("as the first frame was").isEqualTo(sent.getFirst());
    }

    // Harm: a window orders work by the rules from before an edit, or reads them anew for every
    // save.
    @Test
    void changedRulesAloneAreToldOnceAndUnchangedOnesNotAtAll() throws IOException {
        final WorkFacts facts = facts(List.of("ST1"), at("AA1", true));
        send(read("r1", 1, facts, "p1"));
        final String edited = "b".repeat(64);
        send(new WorkFrames.Read("r1", 1L, null, facts, "p1", READY, edited));
        send(new WorkFrames.Read("r2", 1L, null, facts, "p1", READY, edited));
        send(
                new WorkFrames.Read(
                        "r3", null, "The record is closed.", WorkFacts.NONE, null, READY, RULES));
        send(
                new WorkFrames.Read(
                        "r4", null, "The record is closed.", WorkFacts.NONE, null, READY, null));

        assertThat(sent.stream().map(WorkFrame::frame)).containsExactly(0L, 1L, 2L, 0L, 0L);
        assertThat(sent.stream().map(WorkFrame::rules))
                .as("in each whole frame and where it changed, absent when not read")
                .containsExactly(RULES, edited, null, RULES, null);
        assertThat(sent.get(1).stories()).as("no run beside the rules").isNull();
    }

    // Harm: a frame that never reached the window counts as sent, so the next leaves its part out.
    @Test
    void aFrameThatFailedToSendIsNoBaseline() throws IOException {
        send(read("r1", 1, facts(List.of()), null));
        broken = true;
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () ->
                                frames.send(
                                        emitter,
                                        read("r1", 2, facts(List.of(), at("AA1", true)), null)))
                .isInstanceOf(IOException.class);
        broken = false;
        send(read("r1", 2, facts(List.of(), at("AA1", true)), null));

        assertThat(sent.getLast().frame()).isEqualTo(1L);
        assertThat(sent.getLast().issues()).containsExactly(at("AA1", true));
    }

    private void send(final WorkFrames.Read read) throws IOException {
        assertThat(frames.send(emitter, read)).as("sent").isTrue();
    }

    private static WorkFrames.Read read(
            final String revision,
            final long generation,
            final WorkFacts facts,
            final @Nullable String plan) {
        return new WorkFrames.Read(revision, generation, null, facts, plan, READY, RULES);
    }

    private static WorkFacts facts(final List<String> stories, final IssueWork... issues) {
        final SortedMap<String, StoryWork> runs = new TreeMap<>();
        stories.forEach(story -> runs.put(story, new StoryWork(story, RUN, List.of())));
        final SortedMap<String, IssueWork> works = new TreeMap<>();
        for (final IssueWork issue : issues) {
            works.put(issue.issue(), issue);
        }
        return new WorkFacts(runs, works);
    }

    private static IssueWork at(final String issue, final boolean atWork) {
        return new IssueWork(
                issue,
                0L,
                1L,
                atWork,
                false,
                false,
                false,
                IssueWork.AttentionWords.NONE,
                List.of(),
                null,
                null);
    }
}
