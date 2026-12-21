package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.fuin.porelo.wire.varlink.TasksContract;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Porelo's contract as its library carries it still names all the planner calls and reads. */
class PoreloContractTest {

    // Harm: a method or member Porelo renamed is found only when a person's planner reads nothing.
    @ParameterizedTest
    @CsvSource({
        "method Limits,line",
        "method Records,project since from records next",
        "method RecordCalls,project task startedAt updatedAt from toolCalls next",
        "method Reports,task after reports last more",
        "method ReviewOpen,project place task head decision rejectedBy mergedCommit mergedHead"
                + " decisionSince points findings held complete reason version",
        "method VerifySignature,service project bytes signature principal task",
        "method Watch,tasks",
        "method Start,project agent model mode prompt callerKey certifiedAhead conversation result"
                + " given repository readOnly allRepositories rights projectServices container exitCode"
                + " reason",
        "method Result,task now state content takenAt found",
        "method Tell,task text",
        "method Stop,task",
        "method StockLeft,project purpose left",
        "method EndStock,project purpose",
        "type TaskRecord,task name project repository parameters agent model modelFrom effort startedAt"
                + " updatedAt callerKey endedAt end totals toolCallsAsked toolCalls toolCallsNext"
                + " workspace rights readLanded projectServices place held agentEnded ended landed",
        "type ToolCall,task tool kind start startFrom end endFrom command background subAgent",
        "type ParameterValue,values origin",
        "type TaskReport,seq kind text at",
        "type Task,name task project landed ended reports held recordUpdatedAt",
        "error SignatureRefused,reason detail",
        "error ServiceNotSigned,service",
        "error CheckImpossible,detail",
        "error RecordChanged,task",
        "error PlaceUnreadable,reason",
        "error NoPullRequest,",
        "error UnknownForge,",
        "error NoSuchPullRequest,",
        "error HeadNotInGate,"
    })
    void eachMethodAndMemberThePlannerUsesIsInTheContract(final String what, final String members) {
        final String plain = TasksContract.description().replaceAll("(?m)#.*$", "");
        final Matcher found = Pattern.compile("(?m)^" + what + "\\s*\\(").matcher(plain);
        assertThat(found.find()).as("%s is in the contract", what).isTrue();
        final Matcher end = Pattern.compile("(?m)^(method|type|error) ").matcher(plain);
        final String text =
                plain.substring(
                        found.start(), end.find(found.end()) ? end.start() : plain.length());
        if (members == null) {
            return;
        }
        for (final String member : members.split(" ")) {
            assertThat(Pattern.compile("\\b" + member + "\\s*:").matcher(text).find())
                    .as("%s names %s", what, member)
                    .isTrue();
        }
    }
}
