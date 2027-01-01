package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.analysis.Agent;
import org.fuin.porelo.planner.analysis.Event;
import org.fuin.porelo.planner.analysis.IssueWrites;
import org.fuin.porelo.planner.analysis.QuestionAnswer;
import org.fuin.porelo.planner.analysis.Result;
import org.fuin.porelo.planner.analysis.Story;
import org.fuin.porelo.planner.analysis.Task;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/** The analyses' events as lines of their journal. */
class AnalysisCodecTest {

    private static final Instant AT = Instant.parse("2026-12-21T10:00:00Z");

    private static final Task TASK = new Task("machine-a", "project", "task-1");

    /** One event of every kind, each with every optional member it can carry filled. */
    static List<Event> every() {
        return List.of(
                new Event.Made(
                        AT,
                        List.of(
                                new Story(
                                        "o/p#1",
                                        "Story one",
                                        "v1",
                                        List.of(
                                                new Story.Issue(
                                                        "o/porelo#11",
                                                        "Core part",
                                                        "porelo",
                                                        "Text 11",
                                                        "M",
                                                        120,
                                                        "v2"),
                                                new Story.Issue(
                                                        "o/porelo#12",
                                                        "Docs",
                                                        "porelo",
                                                        "Text 12",
                                                        null,
                                                        30,
                                                        "v3",
                                                        30.4)))),
                        Map.of("o/p#1", "v1", "o/porelo#11", "v2"),
                        List.of(
                                new Agent(
                                        "porelo",
                                        Agent.Kind.LANE,
                                        List.of("porelo"),
                                        false,
                                        "author",
                                        "claude",
                                        "opus",
                                        "high"),
                                new Agent(
                                        "Architect",
                                        Agent.Kind.REVIEWER,
                                        List.of("porelo"),
                                        true,
                                        "reviewer",
                                        "codex",
                                        "large")),
                        "plan-d1",
                        "plan:d1"),
                new Event.Made(AT, List.of(), Map.of(), List.of(), "analysis-a1", null),
                new Event.Made(
                        AT,
                        List.of(),
                        Map.of(),
                        List.of(),
                        "analysis-a2",
                        null,
                        new Event.Order(5, 7L, "Mind the old pages."),
                        true,
                        false),
                new Event.Made(
                        AT,
                        List.of(),
                        Map.of(),
                        List.of(),
                        "analysis-a3",
                        null,
                        new Event.Order(null, null, ""),
                        false,
                        true),
                new Event.Starting(AT, "porelo", "planner/analysis/a1/k1"),
                new Event.AgentStarted(AT, "planner/analysis/a1/k1", TASK),
                new Event.AgentStarted(AT, "planner/analysis/a1/k2", null),
                new Event.Started(
                        AT,
                        Event.Why.AGAIN,
                        Map.of("porelo", TASK),
                        AT.plusSeconds(3600),
                        120_000_000L,
                        4000L,
                        List.of(TASK)),
                new Event.ResultTaken(AT, "porelo", "{\"format\":1}", List.of("A fault.")),
                new Event.Answered(
                        AT,
                        "porelo/p1",
                        Event.Kind.ACCEPTED,
                        "Fine.",
                        2,
                        "o/porelo#13",
                        new Result.IssueAnalysis(
                                "p1",
                                "o/porelo#11",
                                "Do it.",
                                "M",
                                90,
                                List.of("x", "y"),
                                "It opens.")),
                new Event.Answered(
                        AT,
                        "porelo/p2",
                        Event.Kind.ACCEPTED,
                        null,
                        null,
                        null,
                        new Result.IssueAnalysis(
                                "p2", "o/porelo#12", "Do it.", null, null, List.of(), null)),
                new Event.Answered(
                        AT,
                        "porelo/p3",
                        Event.Kind.ACCEPTED,
                        null,
                        null,
                        null,
                        new Result.IssueAnalysis(
                                "p3", "o/porelo#13", null, "M", 90, List.of("x"), null)),
                new Event.Answered(
                        AT,
                        "porelo/f1",
                        Event.Kind.REJECTED,
                        null,
                        null,
                        null,
                        new Result.Finding(
                                "f1",
                                Result.FindingKind.CONTRACT,
                                List.of("o/porelo#11", "o/porelo#12"),
                                "They disagree.",
                                true)),
                new Event.Answered(
                        AT,
                        "porelo/n1",
                        Event.Kind.DISCUSSED,
                        "Why?",
                        null,
                        null,
                        new Result.Proposal(
                                "n1",
                                Result.ProposalKind.NEW_ISSUE,
                                "o/porelo#11",
                                "o/p#1",
                                "porelo",
                                "Split",
                                "Needed.",
                                "S",
                                30,
                                "o/porelo#12")),
                new Event.Answered(AT, "porelo/q1", Event.Kind.DISCUSSED, null, null, null, null),
                new Event.QuestionsAnswered(
                        AT,
                        List.of(
                                new QuestionAnswer("porelo/q1", "a", null),
                                new QuestionAnswer("porelo/q2", null, "My words."))),
                new Event.Revised(AT, 3, List.of("o/porelo#11: size M"), true),
                new Event.BoundReached(AT, Event.Bound.USAGE, 7000L, List.of(TASK)),
                new Event.Accepted(AT),
                new Event.Accepted(
                        AT,
                        List.of(TASK),
                        List.of("o/porelo#11"),
                        Map.of("o/porelo#12", "Estimated")),
                new Event.Saving(
                        AT,
                        "s1",
                        true,
                        List.of(
                                new Event.Sent("s1/0", Event.Part.NEW_ISSUE, "porelo/n1", "m1"),
                                new Event.Sent("s1/1", Event.Part.TEXT, "o/porelo#11", "m2")),
                        List.of(
                                new Event.Taken(
                                        "porelo/s1",
                                        new Result.Proposal(
                                                "s1",
                                                Result.ProposalKind.SIZE,
                                                "o/porelo#11",
                                                null,
                                                null,
                                                null,
                                                "Bigger.",
                                                "L",
                                                null,
                                                null)))),
                new Event.Settled(
                        AT,
                        "s1",
                        List.of(
                                new IssueWrites.Outcome(
                                        "s1/0", IssueWrites.Fate.SAVED, "o/porelo#14", null),
                                new IssueWrites.Outcome(
                                        "s1/1", IssueWrites.Fate.REFUSED, null, "Refused."))),
                new Event.EndAsked(AT),
                new Event.Stopped(AT, List.of(TASK)),
                new Event.Ended(AT, List.of(TASK)));
    }

    // Harm: a restart reads back an analysis other than the one journaled.
    @ParameterizedTest
    @MethodSource("every")
    void everyEventKindIsReadBackAsWritten(final Event event) {
        final String line = AnalysisCodec.write(event);

        assertThat(line).as("one line").doesNotContain("\n");
        assertThat(AnalysisCodec.read(line)).as("read back as written").isEqualTo(event);
    }

    // Harm: the list of kinds tested falls behind the kinds an analysis journals.
    @Test
    void theSamplesHoldEveryKind() {
        assertThat(every().stream().map(Object::getClass).distinct().toList())
                .as("every kind of event")
                .containsExactlyInAnyOrder(Event.class.getPermittedSubclasses());
    }

    // Harm: a line the codec never wrote is taken as an event.
    @Test
    void aLineOfNoKnownKindOrWithoutItsMembersIsRefused() {
        assertThatThrownBy(() -> AnalysisCodec.read("{\"at\":\"2026-12-21T10:00:00Z\"}"))
                .as("no kind")
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(
                        () ->
                                AnalysisCodec.read(
                                        "{\"at\":\"2026-12-21T10:00:00Z\",\"kind\":\"other\"}"))
                .as("an unknown kind")
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AnalysisCodec.read("{\"kind\":\"accepted\"}"))
                .as("no time")
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AnalysisCodec.read("{\"at\":"))
                .as("no JSON")
                .isInstanceOf(IllegalArgumentException.class);
    }

    // Harm: an analysis recorded before loses the sizes its agents gave, or is refused for them.
    @Test
    void anAnalysisRecordedBeforeGivesSizes() {
        final Event read =
                AnalysisCodec.read(
                        "{\"at\":\"2026-01-01T00:00:00Z\",\"kind\":\"made\",\"stories\":[],"
                                + "\"seen\":{},\"agents\":[],\"chat\":\"analysis-a1\"}");

        assertThat(read)
                .isInstanceOfSatisfying(
                        Event.Made.class,
                        made -> assertThat(made.sized() && made.planned()).isTrue());
    }
}
