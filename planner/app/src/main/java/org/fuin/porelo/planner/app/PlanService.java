package org.fuin.porelo.planner.app;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.app.answers.Plan;
import org.fuin.porelo.planner.app.answers.PlanBaseline;
import org.fuin.porelo.planner.app.answers.PlanBounds;
import org.fuin.porelo.planner.app.answers.PlanEvent;
import org.fuin.porelo.planner.app.answers.PlanEvents;
import org.fuin.porelo.planner.app.answers.PlanMaker;
import org.fuin.porelo.planner.app.answers.PlanMove;
import org.fuin.porelo.planner.app.answers.PlanPlacement;
import org.fuin.porelo.planner.app.answers.PlanPlacements;
import org.fuin.porelo.planner.app.answers.PlanPreview;
import org.fuin.porelo.planner.app.answers.PlanReason;
import org.fuin.porelo.planner.app.answers.PlanSpot;
import org.fuin.porelo.planner.app.answers.PlanStory;
import org.fuin.porelo.planner.app.answers.PlanStoryBound;
import org.fuin.porelo.planner.app.mock.MockMode;
import org.fuin.porelo.planner.core.Plans;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.core.WorkRun;
import org.fuin.porelo.planner.core.plan.Baseline;
import org.fuin.porelo.planner.core.plan.Forecast;
import org.fuin.porelo.planner.core.plan.Maker;
import org.fuin.porelo.planner.core.plan.Reason;
import org.fuin.porelo.planner.store.PlanStore;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Reads and ends a project's plan and sets its inputs for the controller; a read never waits for a
 * writer.
 */
@Service
public class PlanService {

    /** The most JSON characters a page of the plan's events holds, below which it stays. */
    static final int MOST_PAGE = 60_000;

    /** The characters a page holds besides its events: its members and the longest next. */
    private static final int ENVELOPE = "{\"events\":[],\"next\":}".length() + 20;

    private final Projects projects;
    private final ChangesRegistry changes;

    /** The mock mode's fixed plan, its times counted from {@link #MOCK_START}. */
    static final String MOCK_PLAN = "mock/plan.json";

    /** The start of the mock plan's round, which a read moves to 90 minutes before its own time. */
    private static final Instant MOCK_START = Instant.parse("2026-01-01T14:00:00Z");

    private JsonMapper json = JsonMapper.builder().build();

    private @Nullable ObjectProvider<MockMode> mock;

    /**
     * Makes the service.
     *
     * @param projects the projects the planner plans
     * @param changes the projects' change streams, told when the person ends a plan
     */
    public PlanService(final Projects projects, final ChangesRegistry changes) {
        this.projects = projects;
        this.changes = changes;
    }

    /**
     * Refuses every plan operation, a task's tool among them, unless the installation is the full
     * one, before its request is parsed or a plan is read; the mock mode answers as it always did.
     *
     * @param project the project's checked name
     * @throws WorkRefusal PlansNeedFullInstallation under the minimal installation, naming the step
     *     its fact gives, or InstallationUnreadable with the reason the fact cannot be read
     */
    public void requireInstallation(final String project) {
        if (mock == null || mock.getIfAvailable() == null) {
            projects.installation().requirePlans(project);
        }
    }

    /**
     * Measures a page of events with the application's HTTP mapper, so escaping counts as it is
     * sent.
     *
     * @param json the mapper
     */
    @Autowired
    void json(final JsonMapper json) {
        this.json = json;
    }

    /**
     * Takes the mock mode, which answers a fixed plan.
     *
     * @param mock present only when the planner was started with {@code --mock}
     */
    @Autowired
    void mock(final ObjectProvider<MockMode> mock) {
        this.mock = mock;
    }

    /**
     * Takes the mock store, which keeps a rename of the mock plan until its reset.
     *
     * @param mockStore made only when the planner was started with {@code --mock}
     */
    @Autowired
    void mockStore(final ObjectProvider<org.fuin.porelo.planner.app.mock.MockStore> mockStore) {
        this.mockStore = mockStore;
    }

    private @Nullable ObjectProvider<org.fuin.porelo.planner.app.mock.MockStore> mockStore;

    /**
     * Gives the running plan the name the person chose and answers the plan, without its
     * placements.
     *
     * @param project the project's checked name
     * @param seen the revision the person saw
     * @param name the new name
     * @return the plan at its revision after the rename
     * @throws WorkRefusal {@code NoPlan} when no plan runs, {@code PlanChanged} when the revision
     *     is not the one seen, {@code InvalidInput} for a name outside its rules, {@code
     *     WorkRecordUnavailable} when the plan's log cannot be written
     */
    public Plan rename(final String project, final long seen, final String name) {
        if (mock != null && mock.getIfAvailable() != null && mockStore != null) {
            // The mock reaches no store: it checks the name as a planner does and keeps it in
            // memory until the next reset.
            final String kept = org.fuin.porelo.planner.core.plan.PlanFold.checkedName(name);
            if (kept == null) {
                throw WorkRefusal.invalidInput(
                        project, "A plan's name is 1 to 120 characters on one line.", null);
            }
            mockStore.getObject().planName(kept);
            return mockPlan(false);
        }
        final org.fuin.porelo.planner.core.plan.Plan plan;
        try {
            plan = plans(project).rename(seen, name, project);
        } catch (final PlanStore.Unavailable unwritten) {
            throw WorkRefusal.recordUnavailable(project, String.valueOf(unwritten.getMessage()));
        } catch (final UnsupportedOperationException none) {
            throw WorkRefusal.noPlan(project, "No plan runs in the project.");
        }
        // Nothing placed and nothing on the board changed, so no window or starter is told.
        return answer(plan, false, Facts.NONE);
    }

    /**
     * The project's plan as last computed.
     *
     * @param project the project's checked name
     * @param placements whether the answer names the placements
     * @return the plan
     * @throws WorkRefusal {@code NoPlan} while the project never had one, {@code
     *     WorkRecordUnavailable} when the plan's files cannot be read
     */
    public Plan plan(final String project, final boolean placements) {
        if (mock != null && mock.getIfAvailable() != null) {
            return mockPlan(placements);
        }
        final org.fuin.porelo.planner.core.plan.Plan plan;
        try {
            plan = plans(project).plan();
        } catch (final PlanStore.Unavailable unreadable) {
            throw WorkRefusal.recordUnavailable(project, String.valueOf(unreadable.getMessage()));
        } catch (final UnsupportedOperationException none) {
            throw WorkRefusal.noPlan(project, "The project has no plan.");
        }
        if (plan == null) {
            throw WorkRefusal.noPlan(project, "The project has no plan.");
        }
        return answer(plan, placements, facts(project));
    }

    /**
     * The facts of the board the store holds that a plan's answer names: each issue and story by
     * its id. A store that holds no board yet, or cannot give it, leaves them absent, as the
     * description allows; the plan is answered all the same.
     *
     * @param project the project
     * @return the facts
     */
    private Facts facts(final String project) {
        final org.fuin.porelo.planner.store.Board board;
        try {
            final org.fuin.porelo.planner.store.PlanningStore store = projects.store(project);
            // A store still reading its first board holds none: the plan is answered at once,
            // without the facts, rather than after the whole read.
            if (store.held().isEmpty()) {
                return Facts.NONE;
            }
            board = store.board();
        } catch (final org.fuin.porelo.planner.store.StoreException unread) {
            return Facts.NONE;
        }
        final Map<String, org.fuin.porelo.planner.store.Issue> issues = new LinkedHashMap<>();
        board.issues().forEach(issue -> issues.put(issue.id(), issue));
        final Map<String, org.fuin.porelo.planner.store.Story> stories = new LinkedHashMap<>();
        board.stories().forEach(story -> stories.put(story.id(), story));
        return new Facts(issues, stories);
    }

    /**
     * The board's issues and stories by their ids, which a plan's answer takes its titles, sizes,
     * priorities and links from.
     *
     * @param issues the issues
     * @param stories the stories
     */
    record Facts(
            Map<String, org.fuin.porelo.planner.store.Issue> issues,
            Map<String, org.fuin.porelo.planner.store.Story> stories) {

        /** No facts: every title, size, priority and link absent. */
        static final Facts NONE = new Facts(Map.of(), Map.of());

        /**
         * The issue a group names last: its issue, or for a sub-issue's step that sub-issue; a
         * group of an issue of no story is that issue's own id.
         *
         * @param group the group
         * @return the issue, or null where the board holds none of that id
         */
        org.fuin.porelo.planner.store.@Nullable Issue issueOf(final String group) {
            final int cut = group.lastIndexOf(':');
            return issues.get(cut < 0 ? group : group.substring(cut + 1));
        }
    }

    /**
     * Ends the running plan the person saw.
     *
     * @param project the project's checked name
     * @param seen the revision the person saw
     * @return the plan as ended
     * @throws WorkRefusal {@code NoPlan} when no plan runs, {@code PlanChanged} when the revision
     *     is not the one seen, {@code WorkRecordUnavailable} when the plan's log cannot be written
     */
    public Plan end(final String project, final long seen) {
        try {
            final Plan ended = answer(plans(project).end(seen, project), false, Facts.NONE);
            // The board names its running plan, so its windows learn of the end at once.
            changes.saved(project);
            return ended;
        } catch (final PlanStore.Unavailable unwritten) {
            throw WorkRefusal.recordUnavailable(project, String.valueOf(unwritten.getMessage()));
        } catch (final UnsupportedOperationException none) {
            throw WorkRefusal.noPlan(project, "No plan runs in the project.");
        }
    }

    /**
     * Sets the running plan's inputs the person saw and answers the placements they give.
     *
     * @param project the project's checked name
     * @param seen the revision the person saw
     * @param change the inputs to set
     * @return the placements at the plan's revision after them
     * @throws WorkRefusal {@code NoPlan} when no plan runs, {@code PlanChanged} when the revision
     *     is not the one seen, {@code InvalidInput} for a story or sub-agents refused, {@code
     *     WorkRecordUnavailable} when the plan's log cannot be written
     */
    public PlanPlacements setInputs(
            final String project,
            final long seen,
            final org.fuin.porelo.planner.core.plan.InputsChange change) {
        final org.fuin.porelo.planner.core.plan.Plan plan;
        try {
            plan = plans(project).setInputs(seen, change, project);
        } catch (final PlanStore.Unavailable unwritten) {
            throw WorkRefusal.recordUnavailable(project, String.valueOf(unwritten.getMessage()));
        } catch (final UnsupportedOperationException none) {
            throw WorkRefusal.noPlan(project, "No plan runs in the project.");
        }
        // The new placements start or take back offers, so the starter and the windows look again.
        changes.saved(project);
        // The answer names no facts: it reads no board, and a reader that draws the plan reads it
        // anew.
        return new PlanPlacements(
                plan.revision(),
                plan.placements().stream().map(placed -> placement(placed, null)).toList());
    }

    /**
     * The running plan as given inputs and a further story would place it; nothing is saved and the
     * windows are not told.
     *
     * @param project the project's checked name
     * @param seen the revision the caller saw
     * @param change the inputs to weigh
     * @param story a story of the board to weigh as joined, or null for none
     * @param placements whether the answer names every placement
     * @return the preview
     * @throws WorkRefusal {@code NoPlan} when no plan runs, {@code PlanChanged} when the revision
     *     is not the one seen, {@code InvalidInput} for a story or sub-agents refused, {@code
     *     WorkRecordUnavailable} when the plan's files cannot be read
     */
    public PlanPreview preview(
            final String project,
            final long seen,
            final org.fuin.porelo.planner.core.plan.InputsChange change,
            final @Nullable String story,
            final boolean placements) {
        if (mock != null && mock.getIfAvailable() != null) {
            return mockPreview(placements);
        }
        final org.fuin.porelo.planner.core.plan.PlanPreview preview;
        try {
            preview = plans(project).preview(seen, change, story, project);
        } catch (final PlanStore.Unavailable unreadable) {
            throw WorkRefusal.recordUnavailable(project, String.valueOf(unreadable.getMessage()));
        } catch (final UnsupportedOperationException none) {
            throw WorkRefusal.noPlan(project, "No plan runs in the project.");
        }
        final org.fuin.porelo.planner.core.plan.Plan plan = preview.plan();
        // A preview names no facts: it reads no board, as the inputs it weighs are not saved.
        return new PlanPreview(
                plan.revision(),
                plan.scope().byRun().keySet().stream()
                        .map(each -> story(plan, each, Facts.NONE))
                        .toList(),
                preview.critical(),
                preview.moved().stream()
                        .map(
                                moved ->
                                        new PlanMove(
                                                moved.group(),
                                                spot(moved.from()),
                                                spot(moved.to())))
                        .toList(),
                placements
                        ? plan.placements().stream().map(placed -> placement(placed, null)).toList()
                        : null);
    }

    private static PlanSpot spot(final org.fuin.porelo.planner.core.plan.Placement placed) {
        final @Nullable Instant start = placed.start();
        final @Nullable Instant end = placed.end();
        return new PlanSpot(
                placed.lane(),
                null,
                start == null ? null : start.toString(),
                end == null ? null : end.toString());
    }

    /**
     * The mock mode's preview: its fixed plan, nothing moved.
     *
     * @param placements whether the answer names every placement
     * @return the preview
     */
    private PlanPreview mockPreview(final boolean placements) {
        final Plan plan = mockPlan(true);
        final List<PlanPlacement> placed =
                java.util.Objects.requireNonNullElse(plan.placements(), List.of());
        return new PlanPreview(
                plan.revision(),
                plan.stories(),
                placed.stream()
                        .filter(each -> Boolean.TRUE.equals(each.critical()))
                        .sorted(
                                java.util.Comparator.comparing(
                                        (PlanPlacement each) -> {
                                            final @Nullable String end = each.end();
                                            return end == null ? Instant.MAX : Instant.parse(end);
                                        }))
                        .map(PlanPlacement::group)
                        .toList(),
                List.of(),
                placements ? placed : null);
    }

    /**
     * One page of the plan's events from a revision on: whole events in revision order, none
     * skipped, the page's JSON under {@link #MOST_PAGE} characters, {@code next} on every page but
     * the last.
     *
     * @param project the project's checked name
     * @param since the first revision wanted
     * @return the page
     * @throws WorkRefusal {@code NoPlan} while the project never had one, {@code RevisionGone} with
     *     the oldest kept when {@code since} lies below it, {@code WorkRecordUnavailable} when the
     *     plan's log cannot be read
     */
    public PlanEvents events(final String project, final long since) {
        final Plans plans = plans(project);
        try {
            if (plans.plan() == null) {
                throw WorkRefusal.noPlan(project, "The project has no plan.");
            }
            final Plans.EventPage page =
                    plans.page(
                            since,
                            MOST_PAGE - 1 - ENVELOPE,
                            event -> json.writeValueAsString(event(event)).length());
            return new PlanEvents(
                    page.events().stream().map(PlanService::event).toList(), page.next());
        } catch (final PlanStore.Gone gone) {
            throw WorkRefusal.revisionGone(project, gone.oldest());
        } catch (final PlanStore.Unavailable unreadable) {
            throw WorkRefusal.recordUnavailable(project, String.valueOf(unreadable.getMessage()));
        } catch (final UnsupportedOperationException none) {
            throw WorkRefusal.noPlan(project, "The project has no plan.");
        }
    }

    /**
     * An event as the description answers it.
     *
     * @param event the event
     * @return the answer
     */
    static PlanEvent event(final org.fuin.porelo.planner.core.plan.PlanEvent event) {
        final Maker maker = event.maker();
        return new PlanEvent(
                event.revision(),
                event.at().toString(),
                PlanEvent.KindEnum.fromValue(event.kind().name()),
                new PlanMaker(
                        PlanMaker.KindEnum.fromValue(maker.kind().name()),
                        maker.role(),
                        maker.task()),
                reason(event.reason()),
                event.rule(),
                event.subject(),
                new LinkedHashMap<>(event.change()));
    }

    private Plans plans(final String project) {
        final WorkRun work = projects.work(project);
        final @Nullable Plans plans = work.plans();
        if (plans == null) {
            throw WorkRefusal.noPlan(project, "The project has no plan.");
        }
        return plans;
    }

    /**
     * The plan as the description answers it.
     *
     * @param plan the plan
     * @param placements whether to name the placements
     * @param facts the board's facts the answer names
     * @return the answer
     */
    static Plan answer(
            final org.fuin.porelo.planner.core.plan.Plan plan,
            final boolean placements,
            final Facts facts) {
        final Map<String, PlanStoryBound> storyBounds = new LinkedHashMap<>();
        plan.bounds()
                .storyBounds()
                .forEach(
                        (story, bound) ->
                                storyBounds.put(
                                        story,
                                        new PlanStoryBound(bound.issues(), bound.minutes())));
        final List<PlanStory> stories =
                plan.scope().byRun().keySet().stream()
                        .map(owner -> story(plan, owner, facts))
                        .toList();
        final @Nullable Reason ended = plan.ended();
        return new Plan(
                plan.id(),
                plan.name(),
                Plan.StateEnum.fromValue(plan.state().name()),
                plan.revision(),
                new PlanBounds(
                        plan.bounds().end().toString(),
                        plan.bounds().tokens(),
                        plan.bounds().perModel().isEmpty()
                                ? null
                                : new LinkedHashMap<>(plan.bounds().perModel()),
                        storyBounds.isEmpty() ? null : storyBounds),
                plan.held().stream().map(PlanService::reason).toList(),
                ended == null ? null : reason(ended),
                stories,
                placements
                        ? plan.placements().stream()
                                .map(placed -> placement(placed, facts.issueOf(placed.group())))
                                .toList()
                        : null,
                null);
    }

    private static PlanPlacement placement(
            final org.fuin.porelo.planner.core.plan.Placement placed,
            final org.fuin.porelo.planner.store.@Nullable Issue issue) {
        final @Nullable String size = issue == null ? null : issue.size();
        final @Nullable String priority = issue == null ? null : issue.priority();
        final @Nullable Instant start = placed.start();
        final @Nullable Instant end = placed.end();
        return new PlanPlacement(
                placed.group(),
                placed.lane(),
                placed.subLane(),
                placed.repository(),
                placed.kind(),
                // Absent where it says nothing, as the contract writes no null.
                placed.needs().isEmpty() ? null : placed.needs(),
                placed.critical() ? Boolean.TRUE : null,
                issue == null ? null : issue.title(),
                size == null || !SIZES.contains(size)
                        ? null
                        : PlanPlacement.SizeEnum.fromValue(size),
                priority == null || !PRIORITIES.contains(priority)
                        ? null
                        : org.fuin.porelo.planner.app.answers.Priority.fromValue(priority),
                issue == null ? null : issue.link(),
                placed.parent(),
                placed.step(),
                placed.order(),
                reason(placed.reason()),
                placed.startsNow(),
                start == null ? null : start.toString(),
                end == null ? null : end.toString());
    }

    /** The sizes and priorities the description names; another the store holds is left out. */
    private static final java.util.Set<String> SIZES = java.util.Set.of("XS", "S", "M", "L", "XL");

    private static final java.util.Set<String> PRIORITIES =
            java.util.Set.of("Highest", "High", "Medium", "Low", "Lowest");

    /** A story of the plan's scope, or an issue of no story it holds, with its ends. */
    private static PlanStory story(
            final org.fuin.porelo.planner.core.plan.Plan plan,
            final String story,
            final Facts board) {
        final boolean alone = plan.scope().noStory(story);
        final org.fuin.porelo.planner.store.@Nullable Issue issue =
                alone ? board.issues().get(story) : null;
        final org.fuin.porelo.planner.store.@Nullable Story facts =
                alone ? null : board.stories().get(story);
        final Instant end = plan.bounds().end();
        final @Nullable Baseline baseline = plan.baselines().get(story);
        final @Nullable Forecast forecast = plan.forecasts().get(story);
        final @Nullable Instant p80 = forecast == null ? null : forecast.endWithEveryIssueAtP80();
        return new PlanStory(
                alone ? null : story,
                alone ? story : null,
                baseline == null
                        ? new PlanBaseline(plan.started().toString(), end.toString())
                        : new PlanBaseline(baseline.at().toString(), baseline.end().toString()),
                (forecast == null ? end : forecast.endByEstimates()).toString(),
                p80 == null ? null : p80.toString(),
                issue != null ? issue.title() : facts == null ? null : facts.title(),
                issue != null ? issue.link() : facts == null ? null : facts.link(),
                (forecast == null ? List.<String>of() : forecast.milestones())
                        .stream().map(PlanStory.MilestonesEnum::fromValue).toList());
    }

    private static PlanReason reason(final Reason reason) {
        return new PlanReason(reason.code(), reason.text());
    }

    /**
     * The mock mode's fixed plan, its times moved so that its round started 90 minutes before the
     * read.
     *
     * @param placements whether the answer names the placements
     * @return the plan
     */
    private Plan mockPlan(final boolean placements) {
        final JsonNode tree;
        try (var in =
                new org.springframework.core.io.ClassPathResource(MOCK_PLAN).getInputStream()) {
            tree = json.readTree(in);
        } catch (final java.io.IOException unreadable) {
            throw new java.io.UncheckedIOException(unreadable);
        }
        final java.time.Duration shift =
                java.time.Duration.between(
                        MOCK_START, Instant.now().minus(java.time.Duration.ofMinutes(90)));
        moved(tree, shift);
        final @Nullable String renamed =
                mockStore == null ? null : mockStore.getObject().planName();
        if (renamed != null && tree instanceof ObjectNode plan) {
            plan.put("name", renamed);
        }
        if (!placements && tree instanceof ObjectNode plan) {
            plan.remove("placements");
        }
        return json.treeToValue(tree, Plan.class);
    }

    /**
     * Moves every time in a tree by a shift.
     *
     * @param node the tree
     * @param shift how far
     */
    private static void moved(final JsonNode node, final java.time.Duration shift) {
        if (node instanceof ObjectNode object) {
            for (final String name : List.copyOf(object.propertyNames())) {
                final JsonNode value = object.get(name);
                if (value.isString() && value.asString().matches("\\d{4}-\\d{2}-\\d{2}T.*Z")) {
                    object.put(name, Instant.parse(value.asString()).plus(shift).toString());
                } else {
                    moved(value, shift);
                }
            }
        } else if (node instanceof ArrayNode array) {
            for (final JsonNode element : array) {
                moved(element, shift);
            }
        }
    }
}
