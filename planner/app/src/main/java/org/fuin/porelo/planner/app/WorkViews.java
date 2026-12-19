package org.fuin.porelo.planner.app;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.fuin.porelo.planner.core.Work;
import org.fuin.porelo.planner.core.WorkRule;
import org.fuin.porelo.planner.core.WorkRules;
import org.fuin.porelo.planner.core.WorkRun;
import org.fuin.porelo.planner.core.porelo.Installation;
import org.fuin.porelo.planner.store.Workflow;

/** Maps the work rules and what stands beside a board to the contract records without HTTP. */
final class WorkViews {
    private WorkViews() {}

    /**
     * What an answer says of a project's work beside its board: what Porelo tells of the tasks and
     * the rules the work follows.
     *
     * @param held the held items of the project's tasks
     * @param rules the project's work rules
     */
    record Beside(TaskHelds.Counts held, Work rules) {
        /**
         * What stands beside a project's board now.
         *
         * @param held the held items of the project's tasks
         * @param run the project's runs, which know its rules
         * @return both
         */
        static Beside of(final TaskHelds.Counts held, final WorkRun run) {
            return new Beside(held, run.rules().current());
        }
    }

    /** Maps the port's fact without treating an unreadable installation as a kind. */
    static org.fuin.porelo.planner.app.answers.Installation installation(
            final Installation.Fact fact) {
        return new org.fuin.porelo.planner.app.answers.Installation(
                org.fuin.porelo.planner.app.answers.Installation.KindEnum.fromValue(
                        fact.kind().name()),
                fact.reason());
    }

    /** The sound work rules of a project and every fault, judged on its workflow. */
    static org.fuin.porelo.planner.app.answers.WorkRules workRules(
            final Workflow workflow, final Work work) {
        final WorkRules.Checked checked = WorkRules.check(workflow, work);
        final List<org.fuin.porelo.planner.app.answers.WorkRule> rules = new ArrayList<>();
        checked.rules().forEach((state, rule) -> rules.add(rule(state, rule)));
        return new org.fuin.porelo.planner.app.answers.WorkRules(rules, checked.faults());
    }

    static org.fuin.porelo.planner.app.answers.WorkRule rule(
            final String state, final WorkRule rule) {
        return new org.fuin.porelo.planner.app.answers.WorkRule(
                state,
                rule.from(),
                rule.done(),
                rule.then(),
                rule.blocked(),
                org.fuin.porelo.planner.app.answers.WorkRule.PerEnum.fromValue(
                        rule.per().name().toLowerCase(Locale.ROOT)),
                rule.modes(),
                rule.order(),
                rule.models());
    }
}
