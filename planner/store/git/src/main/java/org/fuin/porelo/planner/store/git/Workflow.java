package org.fuin.porelo.planner.store.git;

import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import org.fuin.porelo.planner.core.StoryState;
import org.jspecify.annotations.Nullable;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.error.MarkedYAMLException;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.ScalarNode;
import org.yaml.snakeyaml.nodes.SequenceNode;
import org.yaml.snakeyaml.nodes.Tag;

/** The states in board order and the phases used to display their progress. */
public final class Workflow {
    /** A named display group, in the file's phase order. */
    public record Phase(String name, List<String> states) {
        /** Keeps the group immutable. */
        public Phase {
            states = List.copyOf(states);
        }
    }

    private record State(
            boolean closed,
            boolean measured,
            boolean working,
            boolean review,
            boolean preAnalysis,
            @Nullable String box) {}

    /** The mark of the state a story without issues stands in until its first issues are made. */
    private static final String PRE_ANALYSIS = "pre-analysis";

    private final String file;
    private final Map<String, State> definitions;
    private final List<String> states;
    private final List<Phase> phases;

    private Workflow(String file, Map<String, State> definitions, List<Phase> phases) {
        this.file = file;
        this.definitions = Map.copyOf(definitions);
        this.states = List.copyOf(definitions.keySet());
        this.phases = List.copyOf(phases);
    }

    /**
     * Reads one strict YAML document; malformed input names its file and line.
     *
     * @param file the workflow file
     * @return the immutable workflow
     * @throws IOException when the file is missing, unreadable or invalid
     */
    public static Workflow read(Path file) throws IOException {
        return parse(file.toString(), Files.readString(file, StandardCharsets.UTF_8));
    }

    /**
     * Reads the text of a workflow file, one strict YAML document, as {@link #read(Path)} reads the
     * file.
     *
     * @param text the text of {@code stories/workflow.yml}
     * @return the immutable workflow
     * @throws IllegalArgumentException when the text is invalid, in the words {@link #read(Path)}
     *     gives with the file named {@code stories/workflow.yml}
     */
    public static Workflow read(String text) {
        try {
            return parse("stories/workflow.yml", text);
        } catch (IOException ex) {
            throw new IllegalArgumentException(ex.getMessage(), ex);
        }
    }

    private static Workflow parse(String file, String text) throws IOException {
        try {
            final Node document = new Yaml().compose(new StringReader(text));
            if (document == null) throw new IOException(file + ":1: expected a workflow mapping");
            final Map<String, Node> root = mapping(file, document, Set.of("states", "phases"));
            final Map<String, State> definitions = new LinkedHashMap<>();
            String reviewed = null;
            String analyzed = null;
            Node analyzedAt = null;
            for (final Node node : sequence(file, required(file, document, root, "states"))) {
                final Map<String, Node> state =
                        mapping(
                                file,
                                node,
                                Set.of(
                                        "name",
                                        "closed",
                                        "measured",
                                        "working",
                                        "review",
                                        PRE_ANALYSIS,
                                        "box"));
                final String name = name(file, required(file, node, state, "name"));
                final boolean closed = bool(file, required(file, node, state, "closed"));
                final boolean measured =
                        state.containsKey("measured") && bool(file, state.get("measured"));
                final boolean working = marked(file, state, "working", name, closed);
                final boolean review = marked(file, state, "review", name, closed);
                final boolean preAnalysis = marked(file, state, PRE_ANALYSIS, name, closed);
                if (working && review)
                    throw fault(file, node, "state " + name + " is marked both working and review");
                final String box = state.containsKey("box") ? box(file, state.get("box")) : null;
                if (working && box != null)
                    throw fault(
                            file,
                            node,
                            "state "
                                    + name
                                    + " is a working state and takes no box; its own box on the board"
                                    + " always bears its name");
                final State read = new State(closed, measured, working, review, preAnalysis, box);
                if (definitions.putIfAbsent(name, read) != null)
                    throw fault(file, node, "duplicate state " + name);
                if (review) {
                    if (reviewed != null)
                        throw fault(
                                file,
                                node,
                                "states " + reviewed + " and " + name + " are both marked review");
                    reviewed = name;
                }
                if (preAnalysis) {
                    if (analyzed != null)
                        throw fault(
                                file,
                                node,
                                "states "
                                        + analyzed
                                        + " and "
                                        + name
                                        + " are both marked "
                                        + PRE_ANALYSIS);
                    analyzed = name;
                    analyzedAt = node;
                }
            }
            if (definitions.isEmpty())
                throw fault(
                        file, required(file, document, root, "states"), "states must not be empty");
            // Without them a hand move would enter a state a run works in, and no story would wait
            // for its review.
            if (definitions.values().stream().noneMatch(State::working))
                throw fault(
                        file,
                        required(file, document, root, "states"),
                        "no state is marked working: true");
            if (reviewed == null)
                throw fault(
                        file,
                        required(file, document, root, "states"),
                        "no state is marked review: true");
            if (analyzed != null && analyzedAt != null) {
                final String misplaced =
                        org.fuin.porelo.planner.store.Workflow.preAnalysisFault(
                                List.copyOf(definitions.keySet()),
                                named(definitions, State::closed),
                                named(definitions, State::measured),
                                named(definitions, State::working),
                                analyzed);
                if (misplaced != null) throw fault(file, analyzedAt, misplaced);
            }
            final List<Phase> phases = new ArrayList<>();
            final Set<String> names = new HashSet<>();
            final Set<String> grouped = new HashSet<>();
            for (final Node node : sequence(file, required(file, document, root, "phases"))) {
                final Map<String, Node> phase = mapping(file, node, Set.of("name", "states"));
                final String name = name(file, required(file, node, phase, "name"));
                if (!names.add(name)) throw fault(file, node, "duplicate phase " + name);
                final List<String> members = new ArrayList<>();
                for (final Node member : sequence(file, required(file, node, phase, "states"))) {
                    final String state = name(file, member);
                    if (!definitions.containsKey(state))
                        throw fault(file, member, "unknown state " + state);
                    if (!grouped.add(state))
                        throw fault(
                                file, member, "state in more than one phase or repeated: " + state);
                    members.add(state);
                }
                phases.add(new Phase(name, members));
            }
            return new Workflow(file, definitions, phases);
        } catch (MarkedYAMLException ex) {
            throw new IOException(
                    file + ":" + (ex.getProblemMark().getLine() + 1) + ": " + ex.getProblem(), ex);
        } catch (org.yaml.snakeyaml.error.YAMLException ex) {
            throw new IOException(file + ":1: invalid YAML: " + ex.getMessage(), ex);
        }
    }

    private static List<String> named(
            final Map<String, State> definitions, final Predicate<State> marked) {
        return definitions.entrySet().stream()
                .filter(each -> marked.test(each.getValue()))
                .map(Map.Entry::getKey)
                .toList();
    }

    /**
     * @return state names in board order
     */
    public List<String> states() {
        return states;
    }

    /**
     * @param state a known state
     * @return whether it is closed
     */
    public boolean closed(String state) {
        return state(state).closed();
    }

    /**
     * Rejected is the one closed state that is not done work: it needs no tested date and
     * contributes no completed-work sample to stage statistics.
     *
     * @param state a known state
     * @return whether the work was rejected
     */
    public boolean rejected(String state) {
        state(state);
        return state.equals("Rejected");
    }

    /**
     * @param state a known state
     * @return whether moving into it needs a stage record
     */
    public boolean measured(String state) {
        return state(state).measured();
    }

    /**
     * The label of each state's box, the board's drop target for a story entering it, by state in
     * board order.
     *
     * @return the labels; a state without a box is left out
     */
    public Map<String, String> boxes() {
        final Map<String, String> boxes = new LinkedHashMap<>();
        for (final String state : states) {
            final String box = state(state).box();
            if (box != null) boxes.put(state, box);
        }
        return boxes;
    }

    /**
     * @return phase groups in display order
     */
    public List<Phase> phases() {
        return phases;
    }

    /**
     * @param state a known state
     * @return its zero-based board position
     */
    public int order(String state) {
        state(state);
        return states.indexOf(state);
    }

    /**
     * This workflow as a board holds it: its states, phases, boxes and what each state is marked
     * as.
     *
     * @return the board's workflow
     */
    public org.fuin.porelo.planner.store.Workflow board() {
        return new org.fuin.porelo.planner.store.Workflow(
                        states,
                        phases.stream()
                                .map(
                                        phase ->
                                                new org.fuin.porelo.planner.store.Workflow.Phase(
                                                        phase.name(), phase.states()))
                                .toList(),
                        states.stream().filter(this::closed).toList(),
                        states.stream().filter(this::measured).toList(),
                        boxes(),
                        states.stream().filter(name -> state(name).working()).toList(),
                        states.stream()
                                .filter(name -> state(name).review())
                                .findFirst()
                                .orElse(null))
                .withPreAnalysis(
                        states.stream()
                                .filter(name -> state(name).preAnalysis())
                                .findFirst()
                                .orElse(null));
    }

    /**
     * The one rule an open story's state is derived from its issues by, or none when this workflow
     * lacks the states it needs.
     *
     * @return the rule, or empty
     */
    public Optional<StoryState> storyRule() {
        return StoryState.of(board(), states.stream().filter(this::rejected).toList());
    }

    /**
     * The state a story's issues give it, by the one rule every store derives it by ({@link
     * StoryState}), applied to a story that leaves its state to its issues.
     *
     * @param stated the state the story's head states, or null when it states none; returned as
     *     given when no issue is left once the rejected ones are left out, or when this workflow
     *     gives no rule
     * @param issueStates the states of the story's issues, in the order its head names them
     * @return the story's state, null only when none is derived and none is stated
     * @throws NullPointerException when {@code issueStates} or one of its states is null
     * @throws IllegalArgumentException when an issue state is unknown to the workflow
     */
    public @Nullable String storyState(@Nullable String stated, List<String> issueStates) {
        issueStates.forEach(this::state);
        final String derived = storyRule().map(rule -> rule.state(issueStates)).orElse(null);
        return derived == null ? stated : derived;
    }

    private State state(String name) {
        final State state = definitions.get(name);
        if (state == null) throw new IllegalArgumentException(file + ": unknown state: " + name);
        return state;
    }

    private static IOException fault(String file, Node node, String message) {
        return new IOException(file + ":" + (node.getStartMark().getLine() + 1) + ": " + message);
    }

    private static Map<String, Node> mapping(String file, Node node, Set<String> allowed)
            throws IOException {
        if (!(node instanceof MappingNode mapping) || !node.getTag().equals(Tag.MAP))
            throw fault(file, node, "expected a mapping");
        final Map<String, Node> result = new LinkedHashMap<>();
        for (final var tuple : mapping.getValue()) {
            final String key = name(file, tuple.getKeyNode());
            if (!allowed.contains(key)) throw fault(file, tuple.getKeyNode(), "unknown key " + key);
            if (result.putIfAbsent(key, tuple.getValueNode()) != null)
                throw fault(file, tuple.getKeyNode(), "duplicate key " + key);
        }
        return result;
    }

    private static Node required(String file, Node node, Map<String, Node> values, String key)
            throws IOException {
        final Node value = values.get(key);
        if (value == null) throw fault(file, node, "missing " + key);
        return value;
    }

    private static List<Node> sequence(String file, Node node) throws IOException {
        if (!(node instanceof SequenceNode list) || !node.getTag().equals(Tag.SEQ))
            throw fault(file, node, "expected a list");
        return list.getValue();
    }

    private static String name(String file, Node node) throws IOException {
        if (!(node instanceof ScalarNode scalar)
                || !node.getTag().equals(Tag.STR)
                || scalar.getValue().isBlank()
                || !scalar.getValue().equals(scalar.getValue().strip())
                || scalar.getValue()
                        .codePoints()
                        .anyMatch(
                                c ->
                                        c == '\n'
                                                || c == '\r'
                                                || c == 0x85
                                                || c == 0x2028
                                                || c == 0x2029)
                || node.getEndMark().getLine() != node.getStartMark().getLine())
            throw fault(
                    file, node, "name must be one nonempty line without surrounding whitespace");
        return scalar.getValue();
    }

    private static String box(String file, Node node) throws IOException {
        final String label = name(file, node);
        if (label.codePointCount(0, label.length())
                > org.fuin.porelo.planner.store.Workflow.MOST_BOX)
            throw fault(
                    file,
                    node,
                    "box must be at most "
                            + org.fuin.porelo.planner.store.Workflow.MOST_BOX
                            + " characters");
        return label;
    }

    /** Whether a state carries a mark; a closed state, where no work is left, carries none. */
    private static boolean marked(
            String file, Map<String, Node> state, String key, String name, boolean closed)
            throws IOException {
        final Node mark = state.get(key);
        if (mark == null || !bool(file, mark)) return false;
        if (closed)
            throw fault(file, mark, "state " + name + " is closed and cannot be marked " + key);
        return true;
    }

    private static boolean bool(String file, Node node) throws IOException {
        if (!(node instanceof ScalarNode scalar)
                || !node.getTag().equals(Tag.BOOL)
                || !(scalar.getValue().equals("true") || scalar.getValue().equals("false")))
            throw fault(file, node, "expected true or false");
        return scalar.getValue().equals("true");
    }
}
