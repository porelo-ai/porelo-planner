package org.fuin.porelo.planner.app.sidesplant;

import java.util.function.Supplier;
import org.fuin.porelo.planner.core.work.Run;

/**
 * The two forms in which a tracker class asks the planner, with who answers them; the test calls
 * this class's parts the tracker's, the planner's and the wiring's.
 */
public final class PlantedQuestions {

    private PlantedQuestions() {}

    /** Asks and gets an answer. */
    public interface Answering {

        boolean works(String issue);
    }

    /** Answers nothing, yet refuses by throwing. */
    public interface Refusing {

        void check(String issue);
    }

    /** The tracker's class that takes what it asks. */
    public static final class Asker {

        /** Takes a question as a type of the platform. */
        public Asker(final Supplier<String> asked) {
            asked.get();
        }
    }

    /** The planner's answer, as a class. */
    public static final class Answers implements Answering {

        @Override
        public boolean works(final String issue) {
            return issue.equals(Run.class.getName());
        }
    }

    /** The planner's refusal, as a lambda no class file names. */
    public static final class Refusals {

        private Refusals() {}

        /** Fills the interface that returns nothing. */
        public static Refusing refusing() {
            return issue -> {
                throw new IllegalStateException(Run.class.getName() + issue);
            };
        }
    }

    /** The wiring, which hands the tracker what reaches the planner. */
    public static final class Wires {

        private Wires() {}

        /** Hands over a supplier that reaches a run. */
        public static Asker wired() {
            return new Asker(() -> Run.class.getName());
        }

        /** Hands over a supplier that reaches nothing of the planner. */
        public static Asker harmless() {
            return new Asker(() -> "none");
        }
    }
}
