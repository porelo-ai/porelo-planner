package org.fuin.porelo.planner.core.deputy;

import org.fuin.porelo.planner.core.AssistantRules;
import org.fuin.porelo.planner.core.PlannerTools;
import org.fuin.porelo.planner.core.Role;
import org.fuin.porelo.planner.core.porelo.PoreloStarts;
import org.fuin.porelo.planner.core.porelo.TaskNames;

/**
 * What an assistant's Start is called with. Its times stand in what it is told alone: the planner
 * counts none of them and sees only that it calls.
 */
public final class AssistantOrder {

    /**
     * The one command the assistant waits with. It prints something in both cases, since a wait
     * that prints nothing is called again and again without its mail being read.
     */
    private static final String WAIT =
            "timeout 570 sh -c 'until find /run/porelo/mail/inbox/new -type f -user root | grep .;"
                    + " do sleep 2; done' || echo \"no message\"";

    private AssistantOrder() {}

    /**
     * Makes the Start of a plan's assistant.
     *
     * @param project the project's name
     * @param plan the plan's id
     * @param name the plan's name
     * @param key the caller key
     * @param role the assistant's role
     * @param rules what the work rules say of an assistant
     * @return the start
     */
    public static PoreloStarts.Offer of(
            final String project,
            final String plan,
            final String name,
            final String key,
            final Role role,
            final AssistantRules rules) {
        return new PlanTaskOrder(
                        project,
                        plan,
                        key,
                        role,
                        rules.agent(),
                        rules.model(),
                        TaskNames.assistant(name))
                .told(prompt(project, plan, rules));
    }

    private static String prompt(
            final String project, final String plan, final AssistantRules rules) {
        return "You are the assistant of the plan "
                + plan
                + " of the project "
                + project
                + ". You watch this plan for the persons in its chat and answer them. You work on"
                + " no issue, change no file, and start and stop nothing.\n\n"
                + PlannerTools.WHERE
                + changes()
                + "Look at the whole plan now with the planner's getPlan. Then go through these"
                + " steps again and again:\n"
                + step(
                        1,
                        "Wait with exactly this one command, in the foreground, with a time limit"
                                + " of 600000 milliseconds: "
                                + WAIT
                                + " - it prints the file of each message that came, or \"no"
                                + " message\".")
                + step(
                        2,
                        "If it printed files, read each message and answer it as your mailbox's"
                                + " guide says: in the plan's chat, the person's name first, and"
                                + " never in a direct chat. Every message gets an answer there"
                                + " before you move it to the read ones, also when the answer is"
                                + " that you do not know or cannot see it. Where an answer or the move"
                                + " fails, run \"sleep 60\" before the next step.")
                + step(
                        3,
                        "After EVERY wait, also after \"no message\", read the plan's events with"
                                + " getPlanEvents, since being the revision you saw last plus one,"
                                + " and go on with the next it names until it names none.")
                + step(
                        4,
                        "Look at the whole plan again with getPlan once "
                                + count(rules.every().toMinutes(), "minute")
                                + " passed since you last did, once "
                                + count(rules.afterTasks(), "task")
                                + " of the plan ended since then, or once a run ended or an issue"
                                + " stopped.")
                + step(5, "Go back to step 1, also after a call of the planner failed.")
                + "\nDo not end by yourself, and never wait in the background: you are gone as soon"
                + " as you end your turn.";
    }

    /** What the assistant may change in its plan, always within what the person set. */
    private static String changes() {
        return "You may change two things in this plan, each only where it helps the plan, always with"
                + " your reason in one line and the plan's revision you saw:\n"
                + "- With the planner's changePlanInputs one input at a time: what is left of an"
                + " issue, a blocker that counts in this plan alone, a lane's sub-agents, or the WIP"
                + " limit, the last two never above what the person set.\n"
                + "- With the planner's splitStory a story of this plan into new issues, up to the"
                + " issues and minutes the person allows for that story: getPlan shows them in"
                + " storyBounds and what is used of them in storyUsed. A story without a bound takes"
                + " none.\n"
                + "A refusal names what stands against it. At BoundReached ask the persons in the"
                + " chat, and never try to get around it. If an answer was lost, send the very same"
                + " call again.\n\n";
    }

    private static String step(final int number, final String words) {
        return number + ". " + words + "\n";
    }

    private static String count(final long many, final String what) {
        return many + " " + what + (many == 1 ? "" : "s");
    }
}
