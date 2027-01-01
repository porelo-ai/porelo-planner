package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.assertj.core.api.Assertions.tuple;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.fuin.porelo.planner.core.Role;
import org.fuin.porelo.planner.core.RunPlace;
import org.fuin.porelo.planner.core.TaskRecord;
import org.fuin.porelo.planner.core.TaskRecords.Unanswered;
import org.fuin.porelo.planner.core.TaskTokens;
import org.fuin.porelo.wire.LimitFactors;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Porelo's task records, read over porelod's socket and checked field by field. */
class PoreloTaskRecordsTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    private static final Instant SINCE = Instant.parse("2026-11-01T00:00:00Z");

    private static final String SECRET = "curl -H 'Authorization: token ghp_SECRET123'";

    private final FakePorelo porelo = new FakePorelo(true);

    // Harm: the planner reads the reports of a task another caller started, or misses its own
    // discussion's task because the key Start was given is not read.
    @Test
    void theCallerKeyOfARecordedAnswerIsReadAndAbsentWhenStartGotNone() throws Exception {
        try (var in =
                PoreloTaskRecordsTest.class.getResourceAsStream(
                        "/porelo/task-records-caller-key.json")) {
            answer(JSON.readTree(in));
        }

        final List<TaskRecord> records =
                records().since("uc", Instant.parse("2026-11-25T07:00:00Z"));

        assertThat(records)
                .extracting(TaskRecord::task, TaskRecord::callerKey)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("porelo-uc-work", "offer-17"),
                        org.assertj.core.groups.Tuple.tuple("porelo-uc-other", null));
    }

    // Harm: the real answer of a Porelo that carries the task's name is refused in some field, or
    // its
    // landing is not found under the task's own branch.
    @Test
    void thePoreloAnswerWithTheTasksOwnNameIsReadWholeWithItsLanding() throws Exception {
        try (var in =
                PoreloTaskRecordsTest.class.getResourceAsStream("/porelo/task-records-name.json")) {
            answer(JSON.readTree(in));
        }

        final List<TaskRecord> records =
                records().since("ordered", Instant.parse("2026-01-01T00:00:00Z"));

        assertThat(records).as("all eight records of the answer").hasSize(8);
        final TaskRecord authored =
                records.stream()
                        .filter(r -> r.closing() != null && !r.closing().landed().isEmpty())
                        .findFirst()
                        .orElseThrow();
        assertThat(List.of(authored.task(), authored.name()))
                .as("the container, then the task's own name")
                .containsExactly("porelo-ordered_authored", "authored");
        assertThat(authored.closing().landed().getFirst().branch())
                .as("the work landed on the branch of the task's own name")
                .isEqualTo("porelo/authored");
        final TaskRecord waiting =
                records.stream()
                        .filter(r -> r.task().equals("porelo-ordered_waiting"))
                        .findFirst()
                        .orElseThrow();
        assertThat(waiting.name()).as("a task with its own name").isEqualTo("waiting");
        assertThat(waiting.closing() == null || waiting.closing().landed().isEmpty())
                .as("a task that did not land has no landing")
                .isTrue();
    }

    // Harm: a key with a line break or past Porelo's bound forges a log line or a match.
    @Test
    void aCallerKeyPastItsBoundOrWithAControlCharacterIsRefused() throws Exception {
        for (final String key : List.of("a\nb", "x".repeat(201))) {
            final ObjectNode one = record();
            one.put("callerKey", key);
            answer(JSON.createArrayNode().add(one));
            assertThat(refusal())
                    .as("the key of %s characters", key.length())
                    .contains("callerKey")
                    .doesNotContain(key);
        }
        final ObjectNode bound = record();
        bound.put("callerKey", "x".repeat(200));
        answer(JSON.createArrayNode().add(bound));
        assertThat(records().since("porelo-planner", SINCE).getFirst().callerKey())
                .as("a key at its bound")
                .hasSize(200);
    }

    // Harm: an issue is charged for cache reads, which run to many times the work, or a second
    // run's
    // start is taken from before it, so the pause between two runs counts as work.
    @Test
    void theRunsOfARecordAreReadWithTheirNewTokensAndEachCallsRun() throws Exception {
        final ObjectNode twice = record();
        twice.put("runs", 2);
        final ObjectNode totals = (ObjectNode) twice.get("totals");
        totals.putObject("cacheRead").put("tokens", 4_000_000).put("missing", 0);
        totals.putObject("cacheWrite").put("tokens", 50).put("missing", 0);
        totals.putObject("reasoning").put("tokens", 20).put("missing", 0);
        ((ObjectNode) twice.get("toolCalls").get(1)).put("run", 2);
        final ObjectNode uncounted = record();
        uncounted.put("task", "t-2");
        uncounted.put("name", "t-2");
        uncounted.put("runs", 1);
        for (final String kind : List.of("input", "cacheWrite", "output")) {
            ((ObjectNode) uncounted.get("totals")).putObject(kind).putNull("tokens");
            ((ObjectNode) uncounted.get("totals").get(kind)).put("missing", 12);
        }
        answer(JSON.createArrayNode().add(twice).add(uncounted));

        final List<TaskRecord> records = records().since("porelo-planner", SINCE);

        assertThat(records)
                .extracting(TaskRecord::runs)
                .as("input, cache writes and output; no count at all is not 0")
                .containsExactly(new TaskRecord.Runs(2, 1350L), new TaskRecord.Runs(1, null));
        assertThat(records.getFirst().calls())
                .extracting(TaskRecord.Call::run)
                .as("the run of each call")
                .containsExactly(null, 2);
    }

    // Harm: a plan's usage is shown short, as a request Porelo counted in part or not at all reads
    // as one counted whole.
    @Test
    void aRecordsTokensAreEveryKindSummedWithTheRequestsThatLackACount() throws Exception {
        final ObjectNode whole = record();
        final ObjectNode totals = (ObjectNode) whole.get("totals");
        totals.putObject("cacheRead").put("tokens", 4000).put("missing", 0);
        totals.putObject("output").put("tokens", 300).put("missing", 0);
        totals.putObject("reasoning").put("tokens", 20).put("missing", 0);
        final ObjectNode short1 = record();
        short1.put("task", "t-2");
        short1.put("name", "t-2");
        final ObjectNode short2 = whole.deepCopy();
        short2.put("task", "t-3");
        short2.put("name", "t-3");
        ((ObjectNode) short2.get("totals").get("output")).put("missing", 1);
        answer(JSON.createArrayNode().add(whole).add(short1).add(short2));

        final List<TaskRecord> records = records().since("porelo-planner", SINCE);

        assertThat(records.getFirst().model())
                .as("the model a plan's bound per model is counted by")
                .isEqualTo("claude-opus");
        assertThat(records)
                .extracting(TaskRecord::task, TaskRecord::tokens)
                .as(
                        "every kind summed, the reasoning within the output; the requests short of a kind")
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("t-1", new TaskTokens(5300, 12, 0)),
                        org.assertj.core.groups.Tuple.tuple("t-2", new TaskTokens(1300, 12, 12)),
                        org.assertj.core.groups.Tuple.tuple("t-3", new TaskTokens(5300, 12, 1)));
    }

    // Harm: a plan stops at its usage bound after its first task, as an agent whose format reports
    // no reasoning, or a task that made no request yet, reads as a usage that is not known.
    @Test
    void aKindNoRequestLeftOutAddsNothingAndLeavesTheSumKnown() throws Exception {
        final ObjectNode answered = record();
        final ObjectNode totals = (ObjectNode) answered.get("totals");
        totals.putObject("cacheRead").put("tokens", 4000).put("missing", 0);
        totals.putObject("output").put("tokens", 300).put("missing", 0);
        totals.putObject("reasoning").putNull("tokens").put("missing", 0);
        final ObjectNode fresh = record();
        fresh.put("task", "t-2");
        fresh.put("name", "t-2");
        final ObjectNode none = (ObjectNode) fresh.get("totals");
        none.put("requests", 0);
        for (final String kind :
                List.of("input", "cacheRead", "cacheWrite", "output", "reasoning")) {
            none.putObject(kind).putNull("tokens").put("missing", 0);
        }
        answer(JSON.createArrayNode().add(answered).add(fresh));

        assertThat(records().since("porelo-planner", SINCE))
                .extracting(TaskRecord::tokens)
                .as("the task that answered, and the one that asked nothing yet")
                .containsExactly(new TaskTokens(5300, 12, 0), new TaskTokens(0, 0, 0));
    }

    // Prevents the velocity from reading a task's times, end or issues other than Porelo recorded.
    @Test
    void aWholeRecordInPorelosFormIsReadWithEveryValue() throws Exception {
        answer(JSON.createArrayNode().add(record()));

        final List<TaskRecord> records = records().since("porelo-planner", SINCE);

        assertThat(records)
                .as("the one record, mapped")
                .containsExactly(
                        new TaskRecord(
                                        "t-1",
                                        "t-1",
                                        "porelo-planner",
                                        "porelo-planner",
                                        List.of("EX12"),
                                        Instant.parse("2026-11-02T10:00:00Z"),
                                        Instant.parse("2026-11-02T12:00:00.123456789Z"),
                                        TaskRecord.End.FAILED,
                                        List.of(
                                                new TaskRecord.Call(
                                                        null,
                                                        Instant.parse("2026-11-02T10:05:00Z"),
                                                        Instant.parse("2026-11-02T10:06:00.5Z")),
                                                new TaskRecord.Call(
                                                        null,
                                                        Instant.parse("2026-11-02T11:00:00Z"),
                                                        null)),
                                        Role.Workspace.OWN,
                                        null,
                                        null)
                                .withTokens(new TaskTokens(1300, 12, 12))
                                .withModel("claude-opus")
                                .withProtection(
                                        new org.fuin.porelo.planner.core.TaskProtection(
                                                true, null, null)));
    }

    // Harm: the planner takes an interrupted task for a running one, or a task Porelo could not
    // bring back for one that comes back, because the restart's word is not read.
    @Test
    void whatARestartMadeOfATaskIsReadWithItsReasonAndItsReturn() throws Exception {
        final ObjectNode waiting = record();
        waiting.put("task", "t-w");
        waiting.putNull("endedAt");
        waiting.putNull("end");
        waiting.put("afterRestart", "WAITING");
        waiting.put("afterRestartWhy", "the vault is locked");
        final ObjectNode back = record();
        back.put("task", "t-b");
        back.putNull("endedAt");
        back.putNull("end");
        back.put("afterRestart", "BACK");
        final ObjectNode none = record();
        none.put("task", "t-n");
        answer(JSON.createArrayNode().add(waiting).add(back).add(none));

        final List<TaskRecord> records = records().since("porelo-planner", SINCE);

        assertThat(records)
                .extracting(TaskRecord::afterRestart)
                .as("each task's state, none for one no restart took")
                .containsExactly(
                        TaskRecord.AfterRestart.WAITING, TaskRecord.AfterRestart.BACK, null);
        assertThat(records.getFirst().afterRestartWhy())
                .as("Porelo's reason")
                .isEqualTo("the vault is locked");
    }

    // Harm: a state of a later Porelo read as no restart would end an interrupted task in the
    // planner; core names it as not known, and the log says what was not known.
    @Test
    void aRestartStateNotKnownIsReadAsNotKnownAndSaidInTheLog() throws Exception {
        final ch.qos.logback.classic.Logger logger =
                (ch.qos.logback.classic.Logger)
                        org.slf4j.LoggerFactory.getLogger(PoreloTaskRecords.class);
        final ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>
                lines = new ch.qos.logback.core.read.ListAppender<>();
        lines.start();
        logger.addAppender(lines);
        try {
            final ObjectNode odd = record();
            odd.putNull("endedAt");
            odd.putNull("end");
            odd.put("afterRestart", "SOMEDAY");
            answer(JSON.createArrayNode().add(odd));

            final TaskRecord read = records().since("porelo-planner", SINCE).getFirst();

            assertThat(read.afterRestart())
                    .as("read as a state core takes as interrupted")
                    .isEqualTo(TaskRecord.AfterRestart.UNKNOWN);
            assertThat(lines.list)
                    .extracting(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
                    .as("said in the log")
                    .anyMatch(line -> line.contains("afterRestart") && line.contains("SOMEDAY"));
        } finally {
            logger.detachAppender(lines);
        }
    }

    // Harm: every pass over one task with a state not known says it again, so the log fills with
    // one line and hides what is new.
    @Test
    void aRestartStateNotKnownIsSaidOncePerTaskAndValueWhateverTheNumberOfPasses()
            throws Exception {
        final ch.qos.logback.classic.Logger logger =
                (ch.qos.logback.classic.Logger)
                        org.slf4j.LoggerFactory.getLogger(PoreloTaskRecords.class);
        final ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>
                lines = new ch.qos.logback.core.read.ListAppender<>();
        lines.start();
        logger.addAppender(lines);
        try {
            final ObjectNode odd = record();
            odd.putNull("endedAt");
            odd.putNull("end");
            odd.put("afterRestart", "SOMEDAY");
            final PoreloTaskRecords records = records();

            answer(JSON.createArrayNode().add(odd));
            records.since("porelo-planner", SINCE);
            answer(JSON.createArrayNode().add(odd));
            records.since("porelo-planner", SINCE);
            odd.put("afterRestart", "ANOTHERDAY");
            answer(JSON.createArrayNode().add(odd));
            records.since("porelo-planner", SINCE);

            assertThat(lines.list)
                    .extracting(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
                    .as("one line for each value of the one task")
                    .filteredOn(line -> line.contains("afterRestart"))
                    .hasSize(2);
        } finally {
            logger.detachAppender(lines);
        }
    }

    // Prevents the planner from losing where a run works and in which kind of workspace, or the
    // items held back from it, as Porelo's record names them.
    @Test
    void aRunsWorkspacePlaceAndHeldItemsAreReadAsTheContractNamesThem() throws Exception {
        final ObjectNode record = record();
        record.set("place", JSON.readTree("{\"gatePush\": {\"name\": \"cart\"}}"));
        record.put("held", 2);
        final ObjectNode other = record();
        other.put("task", "t-2");
        other.put("workspace", "foreign");
        other.set("rights", JSON.readTree("[\"openThreads\", \"report\"]"));
        other.set("readLanded", JSON.readTree("[\"cart\"]"));
        other.put("projectServices", false);
        other.set(
                "place",
                JSON.readTree("{\"gatePush\": {\"repository\": \"shop\", \"name\": \"cart\"}}"));
        final ObjectNode own = record();
        own.put("task", "t-3");
        own.put("workspace", "allRepositories");
        own.set("rights", JSON.createArrayNode());
        own.set("place", JSON.readTree("{\"ownPullRequest\": true}"));
        own.putNull("held");
        answer(JSON.createArrayNode().add(record).add(other).add(own));

        final List<TaskRecord> records = records().since("porelo-planner", SINCE);

        assertThat(records.get(0).workspace())
                .as("Porelo's word own")
                .isEqualTo(Role.Workspace.OWN);
        assertThat(records.get(0).place()).isEqualTo(RunPlace.gate(null, "cart"));
        assertThat(records.get(0).held()).isEqualTo(2);
        assertThat(records.get(1).workspace())
                .as("Porelo's word foreign")
                .isEqualTo(Role.Workspace.FOREIGN);
        assertThat(records.get(1).place()).isEqualTo(RunPlace.gate("shop", "cart"));
        assertThat(records.get(2).workspace())
                .as("a task holding no right, reading every repository")
                .isEqualTo(Role.Workspace.ALL_REPOSITORIES);
        assertThat(records.get(2).place()).isEqualTo(new RunPlace(null, null, true));
        assertThat(records.get(2).held()).as("null in the record").isNull();
    }

    // Prevents a task without a gate, or one Porelo says nothing of, from being shown as whole.
    @Test
    void whatARecordSaysOfItsProtectionIsReadAndNeverTakenForWholeWithoutProof() throws Exception {
        final ObjectNode weaker = record();
        weaker.put("weaker", true);
        weaker.put("runtime", "gvisor");
        weaker.set("lacks", JSON.createArrayNode().add("gate"));
        final ObjectNode whole = record();
        whole.put("task", "t-2");
        whole.put("weaker", false);
        whole.put("runtime", "standard");
        whole.set("lacks", JSON.createArrayNode());
        final ObjectNode silent = record();
        silent.put("task", "t-3");
        silent.remove(List.of("weaker", "runtime", "lacks"));
        final ObjectNode unproven = record();
        unproven.put("task", "t-4");
        unproven.remove(List.of("runtime", "lacks"));
        unproven.put("weaker", false);
        answer(JSON.createArrayNode().add(weaker).add(whole).add(silent).add(unproven));

        assertThat(records().since("porelo-planner", SINCE))
                .extracting(TaskRecord::protection)
                .containsExactly(
                        new org.fuin.porelo.planner.core.TaskProtection(
                                true, "gvisor", List.of("gate")),
                        new org.fuin.porelo.planner.core.TaskProtection(
                                false, "standard", List.of()),
                        new org.fuin.porelo.planner.core.TaskProtection(true, null, null),
                        new org.fuin.porelo.planner.core.TaskProtection(null, null, null));
    }

    // Prevents a record that names no place or held items from failing the read.
    @Test
    void aRecordWithoutPlaceOrHeldItemsIsReadWithNone() throws Exception {
        answer(JSON.createArrayNode().add(record()));

        final TaskRecord read = records().since("porelo-planner", SINCE).getFirst();

        assertThat(read.workspace()).as("the kind Porelo recorded").isEqualTo(Role.Workspace.OWN);
        assertThat(read.place()).isNull();
        assertThat(read.held()).isNull();
    }

    // Prevents a place the contract does not describe from being guessed at: none or two places,
    // an unknown member, a gate push without its name, a false own pull request, an unknown role
    // and a negative count each fail the whole answer, naming the field.
    @ParameterizedTest
    @ValueSource(
            strings = {
                "place={}",
                "place={\"gatePush\":{\"name\":\"cart\"},\"pullRequest\":\"b\"}",
                "place={\"pullRequest\":\"b\",\"forge\":\"x\"}",
                "place={\"gatePush\":{\"repository\":\"shop\"}}",
                "place={\"ownPullRequest\":false}",
                "place=\"gate\"",
                "workspace=\"owner\"",
                "workspace=1",
                "workspace=null",
                "rights=[\"fly\"]",
                "rights=\"push\"",
                "readLanded=[1]",
                "readLanded=[\"../x\"]",
                "projectServices=\"yes\"",
                "held=-1",
                "held=1.5"
            })
    void aPartOrPlaceOutsideTheContractFailsTheAnswerNamingIt(final String member)
            throws Exception {
        final String name = member.substring(0, member.indexOf('='));
        final ObjectNode record = record();
        record.set(name, JSON.readTree(member.substring(member.indexOf('=') + 1)));
        answer(JSON.createArrayNode().add(record));

        assertThat(refusal()).containsAnyOf("field " + name, "records[0]." + name);
    }

    // Prevents the planner from misreading what a real daemon writes for the parts of a start: the
    // answer was recorded from tasks started with an author's parts, a reader's and an author's
    // without the right to push.
    @Test
    void theRecordsOfTasksStartedWithTheirPartsAreReadAsPoreloWroteThem() throws Exception {
        try (var in =
                PoreloTaskRecordsTest.class.getResourceAsStream(
                        "/porelo/task-records-parts.json")) {
            answer(JSON.readTree(in));
        }

        final List<TaskRecord> records =
                records().since("default", Instant.parse("2026-11-27T06:00:00Z"));

        assertThat(records)
                .as("the workspace Porelo recorded for each task, derived by nobody")
                .extracting(TaskRecord::workspace)
                .containsExactly(Role.Workspace.OWN, Role.Workspace.READ_ONLY, Role.Workspace.OWN);
        assertThat(records)
                .as("each task's own gate push, and none for the task that only reads")
                .extracting(TaskRecord::place)
                .containsExactly(RunPlace.gate("r1", "a1"), null, RunPlace.gate("r1", "np1"));
    }

    // Prevents the planner from deriving a part Porelo did not write out: a record without its
    // workspace, rights, read tasks or services fails the whole answer, naming the field.
    @ParameterizedTest
    @ValueSource(strings = {"workspace", "rights", "readLanded", "projectServices"})
    void aRecordWithoutAPartOfItsStartFailsTheAnswerNamingIt(final String member) throws Exception {
        final ObjectNode record = record();
        record.remove(member);
        answer(JSON.createArrayNode().add(record));

        assertThat(refusal()).as("the missing part is named").contains("records[0]." + member);
    }

    // Prevents a velocity from counting tasks Porelo never answered.
    @Test
    void anEmptyAnswerGivesNoRecords() throws Exception {
        answer(JSON.createArrayNode());
        assertThat(records().since("porelo-planner", SINCE)).as("no record").isEmpty();
    }

    // Harm: an end taken without the answer the agent gave, or a landing the record holds lost,
    // so a reader is never offered or a finished build is judged on nothing.
    @Test
    void theAgentsEndAndTheLandingsOfARecordAreRead() throws Exception {
        final ObjectNode record = record();
        record.set(
                "agentEnded",
                JSON.readTree(
                        "{\"at\":\"2026-11-02T12:00:00Z\",\"finished\":true,\"error\":\"\","
                                + "\"source\":\"\",\"unpushed\":2,\"answer\":\"built\","
                                + "\"answerCut\":false,\"limit\":false}"));
        record.set(
                "ended",
                JSON.readTree(
                        "{\"outcome\":\"BLOCKED\",\"why\":\"needs a key\","
                                + "\"at\":\"2026-11-02T12:00:00Z\"}"));
        record.set(
                "landed",
                JSON.readTree(
                        "[{\"branch\":\"porelo/t-1\",\"ref\":\"refs/porelo/landed/t-1/b\","
                                + "\"remote\":\"origin/landed/t-1/b\",\"commit\":\"abc\"}]"));
        answer(JSON.createArrayNode().add(record));

        final TaskRecord.Closing closing =
                records().since("porelo-planner", SINCE).getFirst().closing();

        assertThat(closing).as("the record keeps its closing").isNotNull();
        assertThat(closing.detail().answer()).as("the agent's answer").isEqualTo("built");
        assertThat(closing.detail().unpushed()).as("its unpushed count").isEqualTo(2);
        assertThat(closing.detail().why()).as("the declared reason wins").isEqualTo("needs a key");
        assertThat(closing.detail().outcome())
                .as("the declared outcome")
                .isEqualTo(org.fuin.porelo.planner.core.WorkEnds.Declared.BLOCKED);
        assertThat(closing.landed())
                .extracting(org.fuin.porelo.planner.core.NextStep.Landing::branch)
                .as("the landing")
                .containsExactly("porelo/t-1");
    }

    // Harm: a record that kept no end read as a task that ended with nothing to tell.
    @Test
    void aRecordWithoutTheAgentsEndOrLandingsHoldsNoClosing() throws Exception {
        answer(JSON.createArrayNode().add(record()));

        assertThat(records().since("porelo-planner", SINCE).getFirst().closing())
                .as("absent is not known, so nothing is made of it")
                .isNull();
    }

    // Harm: an end whose unpushed count is no number reads as no unpushed work.
    @Test
    void anAgentsEndWithoutItsUnpushedCountIsRefusedWithItsName() throws Exception {
        final ObjectNode record = record();
        record.set(
                "agentEnded",
                JSON.readTree(
                        "{\"at\":\"2026-11-02T12:00:00Z\",\"finished\":true,\"error\":\"\","
                                + "\"answer\":\"built\"}"));
        answer(JSON.createArrayNode().add(record));

        assertThat(refusal())
                .as("the field named")
                .contains("records[0].agentEnded.unpushed", "MISSING");
    }

    // Prevents a project name from being read by Porelo as an option.
    @Test
    void aProjectThatIsNoRepositoryNameIsRefusedBeforePoreloRuns() {
        assertThatThrownBy(() -> records().since("--all", SINCE))
                .as("a dash-led project")
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(porelo.asked).as("nothing asked").isEmpty();
    }

    /** The place the answer's reader names: a parameter's own members are told as the map. */
    private static String told(final String path) {
        return path.startsWith("parameters.") ? "parameters" : path;
    }

    static Stream<String> fields() {
        final List<String> paths =
                new ArrayList<>(
                        List.of(
                                "task",
                                "name",
                                "project",
                                "parameters.ISSUE.values",
                                "parameters.ISSUE.origin",
                                "modelFrom",
                                "startedAt",
                                "totals",
                                "totals.requests",
                                "toolCallsAsked",
                                "toolCalls"));
        for (final String kind :
                List.of("input", "cacheRead", "cacheWrite", "output", "reasoning")) {
            paths.addAll(List.of("totals." + kind, "totals." + kind + ".missing"));
        }
        for (final String field :
                List.of("task", "tool", "kind", "start", "startFrom", "command", "background")) {
            paths.add("toolCalls[0]." + field);
        }
        return paths.stream();
    }

    // Prevents a record Porelo wrote in another form from being read as if it held the agreed one.
    @ParameterizedTest
    @MethodSource("fields")
    void aMissingFieldIsRefusedWithItsName(final String path) throws Exception {
        final ObjectNode record = record();
        ((ObjectNode) parent(record, path)).remove(last(path));
        answer(JSON.createArrayNode().add(record));

        assertThat(refusal())
                .as("the record and the field named")
                .containsAnyOf(
                        "record 0 (task t-1) field " + path + " is missing",
                        "place=records[0]." + told(path) + ", kind=MISSING");
    }

    static Stream<Arguments> mistyped() {
        return Stream.of(
                Arguments.of("task", NODES.numberNode(7)),
                Arguments.of("name", NODES.numberNode(7)),
                Arguments.of("name", NODES.textNode("not a task name")),
                Arguments.of("project", NODES.nullNode()),
                Arguments.of("repository", NODES.numberNode(7)),
                Arguments.of("parameters", NODES.textNode("EX12")),
                Arguments.of("parameters.ISSUE", NODES.textNode("EX12")),
                Arguments.of("parameters.ISSUE.values", NODES.textNode("EX12")),
                Arguments.of("parameters.ISSUE.values[0]", NODES.nullNode()),
                Arguments.of("parameters.ISSUE.values[0]", NODES.textNode("6\u001b[2J")),
                Arguments.of("parameters.ISSUE.values[0]", NODES.textNode("x".repeat(201))),
                Arguments.of("parameters.ISSUE.origin", NODES.nullNode()),
                Arguments.of("parameters.PHASE.values", NODES.objectNode()),
                Arguments.of("parameters.PHASE.origin", NODES.numberNode(7)),
                Arguments.of("agent", NODES.booleanNode(true)),
                Arguments.of("model", NODES.numberNode(7)),
                Arguments.of("modelFrom", NODES.nullNode()),
                Arguments.of("effort", NODES.numberNode(3)),
                Arguments.of("startedAt", NODES.nullNode()),
                Arguments.of("startedAt", NODES.textNode("2026-11-02T10:00:00+01:00")),
                Arguments.of("startedAt", NODES.textNode("yesterdayZ")),
                Arguments.of("endedAt", NODES.textNode("2026-11-02T12:00:00+00:00")),
                Arguments.of("end", NODES.textNode("finished")),
                Arguments.of("totals", NODES.arrayNode()),
                Arguments.of("totals.requests", NODES.textNode("7")),
                Arguments.of("totals.requests", NODES.numberNode(-1)),
                Arguments.of("totals.requests", NODES.numberNode(1.5)),
                Arguments.of("totals.requests", NODES.nullNode()),
                Arguments.of("totals.input", NODES.nullNode()),
                Arguments.of("totals.cacheRead.tokens", NODES.numberNode(-1)),
                Arguments.of("totals.reasoning.missing", NODES.nullNode()),
                Arguments.of("toolCallsAsked", NODES.textNode("YES")),
                Arguments.of("toolCalls", NODES.objectNode()),
                Arguments.of("toolCalls[0]", NODES.textNode("call")),
                Arguments.of("toolCalls[0].task", NODES.nullNode()),
                Arguments.of("toolCalls[0].tool", NODES.numberNode(7)),
                Arguments.of("toolCalls[0].start", NODES.textNode("2026-11-02T10:05:00+01:00")),
                Arguments.of("toolCalls[0].startFrom", NODES.textNode("guess")),
                Arguments.of("toolCalls[0].startFrom", NODES.nullNode()),
                Arguments.of("toolCalls[0].end", NODES.numberNode(7)),
                Arguments.of("toolCalls[0].endFrom", NODES.textNode("guess")),
                Arguments.of("toolCalls[0].command", NODES.numberNode(7)),
                Arguments.of("toolCalls[0].background", NODES.textNode("true")),
                Arguments.of("toolCalls[0].subAgent", NODES.numberNode(7)));
    }

    // Harm: a container's name is taken for the task's own, so its branch and its readers' landed
    // work are looked for under a name no task has.
    @Test
    void aRecordKeepsTheContainerAsItsTaskAndTheTasksOwnNameBesideIt() throws Exception {
        final ObjectNode one = record();
        one.put("task", "porelo-ordered_authored");
        one.put("name", "authored");
        answer(JSON.createArrayNode().add(one));

        final TaskRecord read = records().since("porelo-planner", SINCE).getFirst();

        assertThat(List.of(read.task(), read.name()))
                .as("the container, then the task's own name")
                .containsExactly("porelo-ordered_authored", "authored");
    }

    // Harm: a record written before Porelo kept the task's name is refused, so every task of such a
    // project is lost to the planner, or its empty name is taken for a task's.
    @Test
    void aRecordWithAnEmptyNameIsReadWithItsNameEmpty() throws Exception {
        final ObjectNode one = record();
        one.put("name", "");
        answer(JSON.createArrayNode().add(one));

        assertThat(records().since("porelo-planner", SINCE).getFirst().name())
                .as("the task identity is gone, so no name is made up")
                .isEmpty();
    }

    // Prevents a value of the wrong type or shape from being read as a time, an end or an issue.
    @ParameterizedTest
    @MethodSource("mistyped")
    void aMistypedFieldIsRefusedWithItsName(final String path, final JsonNode value)
            throws Exception {
        final ObjectNode record = record();
        set(parent(record, path), last(path), value);
        answer(JSON.createArrayNode().add(record));

        assertThat(refusal())
                .as("the record, its task and the field named")
                .containsAnyOf(
                        "record 0 (task t-1) field " + path + " ",
                        "records[0]." + told(path) + ",");
    }

    // Prevents another project's tasks from being counted as this project's work.
    @Test
    void aRecordOfAnotherProjectFailsTheWholeAnswer() throws Exception {
        final ObjectNode other = record();
        other.put("project", "porelo-window");
        answer(JSON.createArrayNode().add(record()).add(other));

        assertThat(refusal())
                .as("the second record's project")
                .contains("record 1", "field project");
    }

    // Prevents a call's end from being taken without Porelo saying how it measured it.
    @ParameterizedTest
    @ValueSource(ints = {0, 1})
    void aCallsEndAndItsSourceComeTogether(final int call) throws Exception {
        final ObjectNode record = record();
        final ObjectNode node = (ObjectNode) record.get("toolCalls").get(call);
        if (call == 0) {
            node.putNull("endFrom");
        } else {
            node.put("endFrom", "stream");
        }
        answer(JSON.createArrayNode().add(record));

        assertThat(refusal())
                .as("the call's endFrom")
                .contains("field toolCalls[" + call + "].endFrom");
    }

    // Prevents a shell command, which may hold a secret, from reaching a message or a log.
    @Test
    void aCommandOnACallThatIsNoShellCallIsRefusedWithoutItsValue() throws Exception {
        final ObjectNode record = record();
        ((ObjectNode) record.get("toolCalls").get(1)).put("command", SECRET);
        answer(JSON.createArrayNode().add(record));

        assertThat(refusal())
                .as("named, never shown")
                .contains("field toolCalls[1].command")
                .doesNotContain("ghp_SECRET123");
    }

    // Prevents an end time without how the task ended from reaching the velocity.
    @Test
    void aRecordTheCoreRefusesFailsTheAnswer() throws Exception {
        final ObjectNode record = record();
        record.putNull("end");
        answer(JSON.createArrayNode().add(record));

        assertThat(refusal()).as("the record named").contains("record 0 (task t-1)");
    }

    // Prevents one task started by hand with an issue value that names no issue of a board, such as
    // "6", from making every record unreadable, so that no place of the project is read again.
    @Test
    void anIssueValueThatNamesNoIssueIdIsLeftOutAndTheRecordRead() throws Exception {
        for (final String plain : List.of("6", "a..b/porelo-x#3", "two words")) {
            final ObjectNode record = record();
            issues(record, plain, "EX12");
            ((ObjectNode) record.get("toolCalls").get(1)).put("subAgent", plain);
            final ObjectNode alone = record();
            issues(alone, plain);
            answer(JSON.createArrayNode().add(record).add(alone));

            final List<TaskRecord> read = records().since("porelo-planner", SINCE);
            assertThat(read).as("both records read beside " + plain).hasSize(2);
            assertThat(read.get(0).issues())
                    .as("the issue id kept beside " + plain)
                    .containsExactly("EX12");
            assertThat(read.get(1).issues())
                    .as("a task for no issue of a board: " + plain)
                    .isEmpty();
            assertThat(read.get(0).calls())
                    .as("a call of a sub-agent named as no issue of a board: " + plain)
                    .extracting(TaskRecord.Call::issue)
                    .containsOnlyNulls();
        }
    }

    // Prevents a task started for several issues from being counted for one of them only, or for
    // none when Porelo writes the list a record of this Porelo holds.
    @Test
    void aTasksIssueParameterIsReadAsItsListOfValuesEachIssueOnce() throws Exception {
        final ObjectNode record = record();
        issues(record, "EX12", "Example-Org/porelo-x#3");
        answer(JSON.createArrayNode().add(record));

        assertThat(records().since("porelo-planner", SINCE).getFirst().issues())
                .as("both issues of the parameter, in Porelo's order")
                .containsExactly("EX12", "Example-Org/porelo-x#3");

        final ObjectNode sixteen = record();
        final String[] most = new String[16];
        for (int i = 1; i <= 16; i++) {
            most[i - 1] = "EX" + i;
        }
        issues(sixteen, most);
        answer(JSON.createArrayNode().add(sixteen));
        assertThat(records().since("porelo-planner", SINCE).getFirst().issues())
                .as("the most values Porelo takes of a list parameter")
                .hasSize(16);

        final ObjectNode owners = record();
        issues(owners, "Org-A/porelo-x#3", "Org-B/porelo-x#3");
        answer(JSON.createArrayNode().add(owners));
        assertThat(records().since("porelo-planner", SINCE).getFirst().issues())
                .as("two owners' issues of one name are two issues")
                .containsExactly("Org-A/porelo-x#3", "Org-B/porelo-x#3");

        final ObjectNode old = record();
        old.putNull("parameters");
        answer(JSON.createArrayNode().add(old));
        assertThat(records().since("porelo-planner", SINCE).getFirst().issues())
                .as("a record that names no parameters is a task for no issue")
                .isEmpty();

        final ObjectNode absent = record();
        absent.remove("parameters");
        answer(JSON.createArrayNode().add(absent));
        assertThat(records().since("porelo-planner", SINCE).getFirst().issues())
                .as("a record kept before parameters is a task for no issue")
                .isEmpty();

        final ObjectNode none = record();
        none.putObject("parameters");
        answer(JSON.createArrayNode().add(none));
        assertThat(records().since("porelo-planner", SINCE).getFirst().issues())
                .as("an empty map of parameters is a task for no issue")
                .isEmpty();

        final ObjectNode other = record();
        ((ObjectNode) other.get("parameters")).remove("ISSUE");
        answer(JSON.createArrayNode().add(other));
        assertThat(records().since("porelo-planner", SINCE).getFirst().issues())
                .as("only the parameter ISSUE names issues")
                .isEmpty();
    }

    // Prevents a record naming one issue twice, or more values than Porelo takes, from being
    // counted as if it were Porelo's.
    @Test
    void anIssueParameterNamingAnIssueTwiceOrMoreThanSixteenValuesIsRefused() throws Exception {
        final ObjectNode twice = record();
        issues(twice, "EX12", "EX12");
        answer(JSON.createArrayNode().add(twice));
        assertThat(refusal()).as("an issue twice").contains("field parameters.ISSUE.values[1]");

        final ObjectNode second = record();
        issues(second, "EX12", "pl61\n");
        answer(JSON.createArrayNode().add(second));
        assertThat(refusal())
                .as("a bad second value named by its place")
                .contains("field parameters.ISSUE.values[1]");

        final ObjectNode many = record();
        final String[] values = new String[17];
        for (int i = 1; i <= 17; i++) {
            values[i - 1] = "EX" + i;
        }
        issues(many, values);
        answer(JSON.createArrayNode().add(many));
        assertThat(refusal())
                .as("seventeen values")
                .contains("field parameters.ISSUE.values")
                .contains("16 values");
    }

    // Prevents a task started for a tracker's issue, which Porelo records with its owner, from
    // failing every answer, or from being counted for no issue of the board; and a call of a
    // sub-agent named as that issue from being lost, while any other name is no issue's.
    @Test
    void aTrackersIssueIsReadAsItsMentionAndASubAgentNamedAsItIsItsCall() throws Exception {
        final ObjectNode record = record();
        issues(record, "Example-Org/porelo-x#12", "Example-Org/porelo-x#13");
        ((ObjectNode) record.get("toolCalls").get(1)).put("subAgent", "Example-Org/porelo-x#13");
        answer(JSON.createArrayNode().add(record));

        final TaskRecord read = records().since("porelo-planner", SINCE).getFirst();
        assertThat(read.issues())
                .as("the task's issues by their mentions")
                .containsExactly("Example-Org/porelo-x#12", "Example-Org/porelo-x#13");
        assertThat(read.calls())
                .as("the sub-agent named as an issue the task owns")
                .extracting(TaskRecord.Call::issue)
                .containsExactly(null, "Example-Org/porelo-x#13");
    }

    // Prevents a sub-agent's name an agent chose from being counted as an issue the task was not
    // started for.
    @Test
    void aSubAgentNamedAsAnIssueTheTaskWasNotStartedForIsNoIssuesCall() throws Exception {
        final ObjectNode record = record();
        ((ObjectNode) record.get("toolCalls").get(1)).put("subAgent", "EX13");
        answer(JSON.createArrayNode().add(record));

        assertThat(records().since("porelo-planner", SINCE).getFirst().calls())
                .as("EX13 is no issue of this task's parameter")
                .extracting(TaskRecord.Call::issue)
                .containsOnlyNulls();
    }

    // Prevents Porelo's naming an effort from failing every answer and so the velocity.
    @Test
    void anEffortNamedIsRead() throws Exception {
        final ObjectNode record = record();
        record.put("effort", "high");
        answer(JSON.createArrayNode().add(record));

        assertThat(records().since("porelo-planner", SINCE)).as("read").hasSize(1);
    }

    // Prevents a call that is no shell call and says so with a null command from failing every
    // answer.
    @Test
    void aNullCommandOnACallThatIsNoShellCallIsRead() throws Exception {
        final ObjectNode record = record();
        ((ObjectNode) record.get("toolCalls").get(1)).putNull("command");
        answer(JSON.createArrayNode().add(record));

        assertThat(records().since("porelo-planner", SINCE)).as("read").hasSize(1);
    }

    // Prevents a task that ended before the time asked from being counted as if it were asked
    // for, or a second time by a caller that reads the earlier time apart.
    @Test
    void aTaskThatEndedBeforeTheTimeAskedFailsTheAnswer() throws Exception {
        final ObjectNode record = record();
        record.put("startedAt", "2026-10-30T10:00:00Z");
        record.put("endedAt", "2026-10-31T23:59:59Z");
        answer(JSON.createArrayNode().add(record));

        assertThat(refusal())
                .as("the record and field named")
                .contains("record 0 (task t-1)")
                .contains("field endedAt ");
    }

    // Prevents one page from being read as all of a project's records, or a record's first calls as
    // all of them.
    @Test
    void recordsAndTheirCallsAreReadOverAllTheirPages() throws Exception {
        final String first = page(record("t-1", 5), cursor("t-2"));
        final String second = page(record("t-2", null), null);
        porelo.answers(
                call ->
                        FakePorelo.map(
                                switch (call.method()) {
                                    case "Records" ->
                                            call.parameters().containsKey("from") ? second : first;
                                    default ->
                                            Long.valueOf(5).equals(call.parameters().get("from"))
                                                    ? "{\"toolCalls\":[" + CALL + "],\"next\":6}"
                                                    : "{\"toolCalls\":[" + CALL + "]}";
                                }));

        final List<TaskRecord> records = records().since("porelo-planner", SINCE);

        assertThat(records)
                .as("each record once, in order")
                .extracting(TaskRecord::task)
                .containsExactly("t-1", "t-2");
        assertThat(records.getFirst().calls()).as("its two calls and one a page").hasSize(4);
        assertThat(porelo.asked)
                .as("what was asked")
                .extracting(FakePorelo.Asked::method, FakePorelo.Asked::parameters)
                .containsExactly(
                        tuple(
                                "Records",
                                Map.of(
                                        "project",
                                        "porelo-planner",
                                        "since",
                                        "2026-11-01T00:00:00Z")),
                        tuple("RecordCalls", calls(5)),
                        tuple("RecordCalls", calls(6)),
                        tuple(
                                "Records",
                                Map.of(
                                        "project",
                                        "porelo-planner",
                                        "since",
                                        "2026-11-01T00:00:00Z",
                                        "from",
                                        FakePorelo.map(cursor("t-2")))));
    }

    /** Refuses an unknown record identity before a required field can be omitted from a call. */
    // Harm: a malformed follow-up hides the invalid record behind a daemon parameter refusal.
    @ParameterizedTest
    @ValueSource(strings = {"task", "startedAt"})
    void callsAreNotAskedWithoutTheRecordsRequiredText(final String field) throws Exception {
        for (final JsonNode value :
                List.of(
                        NODES.nullNode(),
                        NODES.numberNode(7),
                        NODES.booleanNode(true),
                        NODES.arrayNode(),
                        NODES.objectNode())) {
            callsAreNotAskedWithIdentity(field, value);
        }
        callsAreNotAskedWithIdentity(field, null);
    }

    private void callsAreNotAskedWithIdentity(final String field, final @Nullable JsonNode value)
            throws Exception {
        final ObjectNode one = record("t-1", 5);
        if (value == null) {
            one.remove(field);
        } else {
            one.set(field, value);
        }
        porelo.asked.clear();
        porelo.answers(
                call ->
                        FakePorelo.map(
                                call.method().equals("Records")
                                        ? page(one, null)
                                        : "{\"toolCalls\":[]}"));

        assertThat(refusal())
                .as("the unknown identity field is named")
                .contains("records[0]." + field + ",");
        assertThat(porelo.asked)
                .as("no RecordCalls is sent with an unknown identity")
                .extracting(FakePorelo.Asked::method)
                .containsExactly("Records");
    }

    /** Keeps an optional version from being silently dropped when it is not text. */
    // Harm: a page from another version of the record can be joined to the first one.
    @Test
    void callsAreNotAskedWithANonTextRecordVersion() throws Exception {
        callsAreNotAskedWithIdentity("updatedAt", NODES.numberNode(7));
    }

    /** Allows the optional version to be absent or null without changing the identity. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void callsKeepTheirRequiredTextWhenTheVersionIsUnknown(final boolean explicitNull)
            throws Exception {
        final ObjectNode one = record("t-1", 5);
        if (explicitNull) {
            one.putNull("updatedAt");
        } else {
            one.remove("updatedAt");
        }
        porelo.answers(
                call ->
                        FakePorelo.map(
                                call.method().equals("Records")
                                        ? page(one, null)
                                        : "{\"toolCalls\":[]}"));

        records().since("porelo-planner", SINCE);

        assertThat(porelo.asked.get(1).parameters())
                .as("the required strings and integer position, with no optional version")
                .containsExactlyInAnyOrderEntriesOf(
                        Map.of(
                                "project", "porelo-planner",
                                "task", "t-1",
                                "startedAt", "2026-11-02T10:00:00Z",
                                "from", 5L));
    }

    /** Refuses an invalid named cursor before forwarding it as Records.from. */
    // Harm: a malformed cursor turns a bad answer into a malformed daemon request.
    @Test
    void recordsAreNotAskedWithAMalformedCursor() throws Exception {
        final ObjectNode one = record("t-1", null);
        final List<JsonNode> invalid = new ArrayList<>();
        invalid.add(NODES.textNode("cursor"));
        invalid.add(NODES.numberNode(7));
        invalid.add(NODES.booleanNode(true));
        invalid.add(NODES.arrayNode());
        for (final String field : List.of("asOf", "startedAt", "task")) {
            final ObjectNode missing = (ObjectNode) JSON.readTree(cursor("t-2"));
            missing.remove(field);
            invalid.add(missing);
            for (final JsonNode value :
                    List.of(
                            NODES.nullNode(),
                            NODES.numberNode(7),
                            NODES.booleanNode(true),
                            NODES.arrayNode(),
                            NODES.objectNode())) {
                final ObjectNode wrong = (ObjectNode) JSON.readTree(cursor("t-2"));
                wrong.set(field, value);
                invalid.add(wrong);
            }
        }
        for (final JsonNode next : invalid) {
            porelo.asked.clear();
            porelo.answers(
                    call ->
                            FakePorelo.map(
                                    call.parameters().containsKey("from")
                                            ? "{\"records\":[]}"
                                            : page(one, next.toString())));

            assertThat(refusal()).as("the malformed cursor is named").contains("place=next");
            assertThat(porelo.asked).as("no request forwards a malformed cursor").hasSize(1);
        }
    }

    private static String cursor(final String task) {
        return "{\"asOf\":\"2026-11-03T00:00:00Z\","
                + "\"startedAt\":\"2026-11-02T10:00:00Z\",\"task\":\""
                + task
                + "\"}";
    }

    private static Map<String, Object> calls(final int from) {
        return Map.of(
                "project",
                "porelo-planner",
                "task",
                "t-1",
                "startedAt",
                "2026-11-02T10:00:00Z",
                "updatedAt",
                "2026-11-02T12:00:01Z",
                "from",
                (long) from);
    }

    // Prevents calls of two states of one record from being joined.
    @Test
    void aRecordChangedInTheMiddleIsReadAnewAndThreeTimesAtMost() throws Exception {
        final int[] changed = {1};
        final String first = page(record("t-1", 5), null);
        porelo.answers(
                call -> {
                    if (call.method().equals("RecordCalls") && changed[0]-- > 0) {
                        throw FakePorelo.refusal("RecordCalls", "RecordChanged", Map.of());
                    }
                    return FakePorelo.map(
                            call.method().equals("Records")
                                    ? first
                                    : "{\"toolCalls\":[" + CALL + "]}");
                });

        assertThat(records().since("porelo-planner", SINCE).getFirst().calls())
                .as("the calls of the second reading alone")
                .hasSize(3);

        porelo.asked.clear();
        changed[0] = 1000;
        assertThat(refusal()).as("a record that changes each time").contains("RecordChanged");
        assertThat(porelo.asked).as("three readings of two calls").hasSize(6);
    }

    // Prevents pages that repeat or never end from holding a thread or the memory for ever.
    @Test
    void pagesThatDoNotGoOnOrAreTooManyOrTooSlowFailTheReading() throws Exception {
        porelo.answer(page(record("t-1", null), cursor("t-1")));
        assertThat(refusal()).as("the same next twice").contains("do not go on");

        final String same = page(record("t-1", 5), null);
        porelo.answers(
                call ->
                        FakePorelo.map(
                                call.method().equals("Records")
                                        ? same
                                        : "{\"toolCalls\":[" + CALL + "],\"next\":5}"));
        assertThat(refusal()).as("the same position twice").contains("do not go on");

        final ObjectNode endless = record("t-1", null);
        final int[] page = {0};
        porelo.answers(call -> FakePorelo.map(page(endless, cursor("t-" + page[0]++))));
        assertThat(refusal()).as("ever another page").contains("more than 1000 pages");

        final long[] now = {0};
        assertThatThrownBy(
                        () ->
                                new PoreloTaskRecords(
                                                porelo,
                                                Duration.ofSeconds(60),
                                                () -> now[0] += Duration.ofSeconds(20).toNanos())
                                        .since("porelo-planner", SINCE))
                .as("pages slower than the whole reading may take")
                .isInstanceOf(Unanswered.class)
                .hasMessageContaining("within 60 s");
        assertThat(porelo.limits.subList(porelo.limits.size() - 2, porelo.limits.size()))
                .as("each page waits no longer than is left")
                .containsExactly(Duration.ofSeconds(40), Duration.ofSeconds(20));
    }

    // Prevents a daemon that went away from being read as a project without tasks.
    @Test
    void anAnswerWithoutItsListOrARefusalIsNeverReadAsNoRecords() {
        for (final String text : List.of("{}", "{\"records\":null}", "{\"records\":{}}")) {
            porelo.answer(text);
            assertThat(refusal()).as("the answer %s", text).contains("place=records");
        }
        porelo.refuse("InvalidParameter", Map.of("parameter", "since"));
        assertThat(refusal()).as("a refusal").contains("refused Records");
    }

    private static final String CALL =
            "{\"task\":\"t-1\",\"tool\":\"x\",\"kind\":\"a later kind\",\"background\":false,"
                    + "\"start\":\"2026-11-02T10:05:00Z\",\"startFrom\":\"stream\"}";

    private static ObjectNode record(final String task, final Integer next) throws Exception {
        final ObjectNode record = record();
        record.put("task", task);
        record.put("updatedAt", "2026-11-02T12:00:01Z");
        if (next != null) {
            record.put("toolCallsNext", next);
        }
        return record;
    }

    private static String page(final ObjectNode record, final String next) {
        return "{\"records\":[" + record + "]" + (next == null ? "" : ",\"next\":" + next) + "}";
    }

    private PoreloTaskRecords records() {
        return new PoreloTaskRecords(porelo, LimitFactors.DEFAULT);
    }

    private String refusal() {
        final Unanswered refused =
                catchThrowableOfType(
                        Unanswered.class, () -> records().since("porelo-planner", SINCE));
        assertThat(refused).as("the answer refused").isNotNull();
        return refused.getMessage();
    }

    private void answer(final JsonNode json) throws Exception {
        porelo.answer(JSON.writeValueAsString(JSON.createObjectNode().set("records", json)));
    }

    /** One record as Porelo writes it, a shell call and a sub-agent's running call. */
    private static ObjectNode record() throws Exception {
        return (ObjectNode)
                JSON.readTree(
                        """
                        {
                          "task": "t-1",
                          "name": "t-1",
                          "project": "porelo-planner",
                          "repository": "porelo-planner",
                          "parameters": {
                            "ISSUE": {"values": ["EX12"], "origin": "form"},
                            "PHASE": {"values": ["build:implement"], "origin": "form"}
                          },
                          "agent": "claude",
                          "model": "claude-opus",
                          "modelFrom": "stream",
                          "effort": null,
                          "startedAt": "2026-11-02T10:00:00Z",
                          "endedAt": "2026-11-02T12:00:00.123456789Z",
                          "end": "failed",
                          "totals": {
                            "requests": 12,
                            "input": {"tokens": 1000, "missing": 0},
                            "cacheRead": {"tokens": null, "missing": 12},
                            "cacheWrite": {"tokens": 0, "missing": 0},
                            "output": {"tokens": 300, "missing": 1},
                            "reasoning": {"tokens": null, "missing": 12}
                          },
                          "toolCallsAsked": "ASKED",
                          "workspace": "own",
                          "rights": ["push", "reply"],
                          "readLanded": [],
                          "projectServices": true,
                          "toolGrants": [],
                          "unknownExtra": {"ignored": true},
                          "toolCalls": [
                            {"task": "t-1", "tool": "Bash", "kind": "shell",
                             "start": "2026-11-02T10:05:00Z", "startFrom": "stream",
                             "end": "2026-11-02T10:06:00.5Z", "endFrom": "duration",
                             "command": "*** masked ***", "background": false, "subAgent": null},
                            {"task": "t-1", "tool": "Agent", "kind": "sub-agent",
                             "start": "2026-11-02T11:00:00Z", "startFrom": "arrival",
                             "end": null, "endFrom": null, "background": true, "subAgent": "worker-2"}
                          ]
                        }
                        """);
    }

    /** Replaces the record's ISSUE parameter by the values given. */
    private static void issues(final ObjectNode record, final String... values) {
        final ArrayNode list =
                ((ObjectNode) record.get("parameters")).putObject("ISSUE").putArray("values");
        for (final String value : values) {
            list.add(value);
        }
        ((ObjectNode) record.get("parameters").get("ISSUE")).put("origin", "form");
    }

    private static JsonNode parent(final ObjectNode record, final String path) {
        JsonNode node = record;
        final String[] parts = path.split("\\.");
        for (int i = 0; i < parts.length - 1; i++) {
            node = step(node, parts[i]);
        }
        final String lastPart = parts[parts.length - 1];
        return lastPart.endsWith("]")
                ? node.get(lastPart.substring(0, lastPart.indexOf('[')))
                : node;
    }

    private static JsonNode step(final JsonNode node, final String part) {
        final int bracket = part.indexOf('[');
        if (bracket < 0) {
            return node.get(part);
        }
        return node.get(part.substring(0, bracket))
                .get(Integer.parseInt(part.substring(bracket + 1, part.length() - 1)));
    }

    private static String last(final String path) {
        final String part = path.substring(path.lastIndexOf('.') + 1);
        final int bracket = part.indexOf('[');
        return bracket < 0 ? part : part.substring(bracket + 1, part.length() - 1);
    }

    private static void set(final JsonNode parent, final String name, final JsonNode value) {
        if (parent instanceof ArrayNode array) {
            array.set(Integer.parseInt(name), value);
        } else {
            ((ObjectNode) parent).set(name, value);
        }
    }
}
