package org.fuin.porelo.planner.core.porelo;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.fuin.porelo.planner.core.Role;
import org.fuin.porelo.planner.core.WorkOrder;
import org.fuin.porelo.planner.core.plan.Placement;
import org.fuin.porelo.planner.core.plan.PlanHeld;
import org.fuin.porelo.planner.core.plan.Reason;
import org.fuin.porelo.planner.core.work.Offered;
import org.junit.jupiter.api.Test;

class PlacedOffersTest {

    private static final Role AUTHOR =
            new Role(
                    "author",
                    Role.End.PUSHES_WORK,
                    Role.Workspace.OWN,
                    false,
                    true,
                    List.of(Role.Right.PUSH, Role.Right.REPLY));

    private static final Instant SINCE = Instant.parse("2026-01-01T09:00:00Z");

    private final MovingClock clock = new MovingClock();
    private final LanePlacements placements = new LanePlacements();
    private final PlacedOffers placed =
            new PlacedOffers(
                    placements, candidate -> candidate.run() + "/" + repository(candidate), clock);

    /** A clock the test moves. */
    private static final class MovingClock extends Clock {
        private Instant now = Instant.parse("2026-01-01T10:00:00Z");

        void advance(final Duration by) {
            now = now.plus(by);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(final ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    /**
     * Places the groups of each lane in the order they were added: the first group of a lane that
     * runs nothing starts, every other waits with LANE_BUSY while a group of the lane runs.
     */
    private static final class LanePlacements
            implements java.util.function.Supplier<List<Placement>> {
        private final Map<String, String> lanes = new LinkedHashMap<>();
        private final Set<String> running = new LinkedHashSet<>();
        private final Map<String, String> waits = new LinkedHashMap<>();
        private int reads;

        void add(final String group, final String lane) {
            lanes.put(group, lane);
        }

        void ended(final String group) {
            running.remove(group);
            lanes.remove(group);
        }

        @Override
        public List<Placement> get() {
            reads++;
            final List<Placement> answer = new ArrayList<>();
            final Set<String> taken = new LinkedHashSet<>();
            running.forEach(group -> taken.add(lanes.get(group)));
            int order = 0;
            for (final Map.Entry<String, String> each : lanes.entrySet()) {
                final String group = each.getKey();
                final String lane = each.getValue();
                if (running.contains(group)) {
                    continue;
                }
                final String waiting = waits.get(group);
                if (waiting != null) {
                    answer.add(
                            new Placement(
                                    group,
                                    lane,
                                    Placement.GROUP,
                                    ++order,
                                    new Reason(waiting, waiting),
                                    false,
                                    null,
                                    null));
                } else if (taken.add(lane)) {
                    answer.add(
                            new Placement(
                                    group,
                                    lane,
                                    Placement.GROUP,
                                    ++order,
                                    new Reason("STORY_ORDER", "Its turn in the lane."),
                                    true,
                                    null,
                                    null));
                } else {
                    answer.add(
                            new Placement(
                                    group,
                                    lane,
                                    Placement.GROUP,
                                    ++order,
                                    new Reason("LANE_BUSY", "Another group works in the lane."),
                                    false,
                                    null,
                                    null));
                }
            }
            return answer;
        }
    }

    private static String repository(final OfferStarts.Candidate candidate) {
        return candidate.offered().task().repository();
    }

    private static OfferStarts.Candidate candidate(final String offer, final String run) {
        return candidate(offer, run, "claude");
    }

    private static OfferStarts.Candidate candidate(
            final String offer, final String run, final String agent) {
        return new OfferStarts.Candidate(
                new Offered(
                        offer,
                        new WorkOrder.Task(
                                "repo",
                                List.of("repo#1"),
                                AUTHOR,
                                agent,
                                "opus",
                                null,
                                "UNATTENDED",
                                "go")),
                null,
                run,
                false);
    }

    private static PlanHolds.Inputs free(final StartsHolds.Held starts) {
        return new PlanHolds.Inputs(starts, false, PlanHolds.Usage.NONE, true, true);
    }

    private static PlanHolds.Inputs free() {
        return free(new StartsHolds.Held.None());
    }

    private static StartsHolds.Held held(final StartsHolds.Hold... holds) {
        return new StartsHolds.Held.Standing(List.of(holds));
    }

    private static StartsHolds.Hold emergency() {
        return new StartsHolds.Hold("emergency", "e1", SINCE, "person:cli");
    }

    private static StartsHolds.Hold restart() {
        return new StartsHolds.Hold("restart", "r1", SINCE, null);
    }

    private static List<String> offers(final PlacedOffers.Decision decision) {
        return decision.offered().stream().map(each -> each.offered().offer()).toList();
    }

    private static List<PlanHeld.Code> codes(final PlacedOffers.Decision decision) {
        return decision.plan().shown().stream().map(PlanHeld::code).toList();
    }

    @Test
    void
            the_second_story_on_one_repository_waits_with_lane_busy_and_is_offered_once_the_first_ended() {
        placements.add("s1/repo", "repo");
        placements.add("s2/repo", "repo");
        placements.running.add("s1/repo");

        final PlacedOffers.Decision busy =
                placed.decide(
                        List.of(candidate("o2", "s2")),
                        Set.of(),
                        PlanHolds.of(free()),
                        Map.of(),
                        Set.of());

        assertThat(offers(busy))
                .as("the second story's group is not offered while the first works its lane")
                .isEmpty();
        assertThat(busy.held())
                .as("it is held back with its placement's reason")
                .containsExactly(
                        new PlacedOffers.HeldGroup(
                                "o2",
                                "s2/repo",
                                "repo",
                                "LANE_BUSY",
                                "Another group works in the lane."));

        placements.ended("s1/repo");
        final PlacedOffers.Decision freed =
                placed.decide(
                        List.of(candidate("o2", "s2")),
                        Set.of(),
                        PlanHolds.of(free()),
                        Map.of(),
                        Set.of());

        assertThat(offers(freed))
                .as("once the first ended, the second is offered by itself")
                .containsExactly("o2");
        assertThat(freed.held()).as("and nothing is held back").isEmpty();
    }

    @Test
    void one_story_with_free_lanes_waits_for_nothing() {
        placements.add("s1/repo", "repo");

        final PlacedOffers.Decision decision =
                placed.decide(
                        List.of(candidate("o1", "s1")),
                        Set.of(),
                        PlanHolds.of(free()),
                        Map.of(),
                        Set.of());

        assertThat(offers(decision)).as("its group is offered at once").containsExactly("o1");
        assertThat(decision.plan().shown()).as("and the plan is never held").isEmpty();
    }

    @Test
    void a_group_the_plan_no_longer_places_is_taken_back_unchanged_and_one_in_flight_stays() {
        placements.add("s1/repo", "repo");
        placements.add("s2/other", "other");
        final OfferStarts.Candidate first = candidate("o1", "s1");
        final OfferStarts.Candidate second =
                new OfferStarts.Candidate(
                        new Offered(
                                "o2",
                                new WorkOrder.Task(
                                        "other",
                                        List.of("other#1"),
                                        AUTHOR,
                                        "codex",
                                        "gpt",
                                        null,
                                        "UNATTENDED",
                                        "go")),
                        null,
                        "s2",
                        false);
        placed.decide(List.of(first, second), Set.of(), PlanHolds.of(free()), Map.of(), Set.of());
        placements.waits.put("s1/repo", "INPUT_CHANGED");
        placements.waits.put("s2/other", "INPUT_CHANGED");

        final PlacedOffers.Decision decision =
                placed.decide(
                        List.of(first, second),
                        Set.of("o2"),
                        PlanHolds.of(free()),
                        Map.of(),
                        Set.of());

        assertThat(offers(decision))
                .as("an offer whose Start is in flight stays offered")
                .containsExactly("o2");
        assertThat(decision.takenBack())
                .as("an offer not started is taken back")
                .containsExactly("o1");
        assertThat(decision.held())
                .as("and held back with its placement's reason")
                .extracting(PlacedOffers.HeldGroup::reasonCode)
                .containsExactly("INPUT_CHANGED");

        placements.waits.clear();
        final PlacedOffers.Decision again =
                placed.decide(
                        List.of(first, second), Set.of(), PlanHolds.of(free()), Map.of(), Set.of());

        assertThat(again.offered())
                .as("placed again, the very offer comes back with the settings the person chose")
                .containsExactly(first, second);
    }

    @Test
    void a_group_the_plan_does_not_place_is_held_back() {
        final PlacedOffers.Decision decision =
                placed.decide(
                        List.of(candidate("o1", "s1")),
                        Set.of(),
                        PlanHolds.of(free()),
                        Map.of(),
                        Set.of());

        assertThat(offers(decision)).as("a group without placement is not offered").isEmpty();
        assertThat(decision.held())
                .as("it waits as not placed")
                .extracting(PlacedOffers.HeldGroup::reasonCode)
                .containsExactly(PlacedOffers.NOT_PLACED);
    }

    @Test
    void an_emergency_hold_starts_nothing_and_its_lift_goes_on() {
        placements.add("s1/repo", "repo");

        final PlacedOffers.Decision held =
                placed.decide(
                        List.of(candidate("o1", "s1")),
                        Set.of(),
                        PlanHolds.of(free(held(emergency()))),
                        Map.of(),
                        Set.of());

        assertThat(offers(held)).as("nothing starts under the hold").isEmpty();
        assertThat(codes(held)).as("the hold is shown").containsExactly(PlanHeld.Code.STARTS_HELD);
        assertThat(held.plan().shown().getFirst().holds())
                .as("by its kind, since and who set it")
                .containsExactly(
                        new PlanHeld.Hold("emergency", "e1", SINCE, "person:cli", List.of(), true));
        assertThat(held.held())
                .as("the group placed to start is kept, with the plan's reason alone")
                .containsExactly(new PlacedOffers.HeldGroup("o1", "s1/repo", "repo", null, null));

        final PlacedOffers.Decision lifted =
                placed.decide(
                        List.of(candidate("o1", "s1")),
                        Set.of(),
                        PlanHolds.of(free()),
                        Map.of(),
                        Set.of());

        assertThat(offers(lifted))
                .as("after the lift the kept offer goes on")
                .containsExactly("o1");
    }

    @Test
    void a_restart_hold_alone_starts_nothing_and_shows_no_reason_and_no_event() {
        placements.add("s1/repo", "repo");

        final PlacedOffers.Decision held =
                placed.decide(
                        List.of(candidate("o1", "s1")),
                        Set.of(),
                        PlanHolds.of(free(held(restart()))),
                        Map.of(),
                        Set.of());

        assertThat(offers(held)).as("nothing starts under the restart hold").isEmpty();
        assertThat(held.plan().shown()).as("the restart hold is no reason of the plan").isEmpty();
        assertThat(held.held())
                .as("the group placed to start is kept without a reason")
                .containsExactly(new PlacedOffers.HeldGroup("o1", "s1/repo", "repo", null, null));

        final PlacedOffers.Decision lifted =
                placed.decide(
                        List.of(candidate("o1", "s1")),
                        Set.of(),
                        PlanHolds.of(free()),
                        Map.of(),
                        Set.of());

        assertThat(offers(lifted)).as("after its lift the group starts").containsExactly("o1");
    }

    @Test
    void beside_an_emergency_hold_a_restart_hold_is_not_shown() {
        final PlanHolds.Reasons reasons = PlanHolds.of(free(held(restart(), emergency())));

        assertThat(reasons.shown())
                .as("one reason")
                .singleElement()
                .satisfies(
                        reason ->
                                assertThat(reason.holds())
                                        .as("naming the emergency hold alone")
                                        .extracting(PlanHeld.Hold::kind)
                                        .containsExactly("emergency"));
    }

    @Test
    void a_hold_of_a_kind_not_known_is_shown_by_its_word_and_a_host_hold_offers_no_lift() {
        final PlanHolds.Reasons reasons =
                PlanHolds.of(
                        free(
                                held(
                                        new StartsHolds.Hold("audit", "a1", null, "person:x"),
                                        new StartsHolds.Hold(
                                                "host",
                                                "h1",
                                                SINCE,
                                                "host:porelo-host",
                                                List.of("lock", "down")))));

        assertThat(reasons.startsNothing()).as("a kind not known holds").isTrue();
        assertThat(reasons.shown().getFirst().holds())
                .as("each hold by its word, the host's with its reasons and no lift")
                .containsExactly(
                        new PlanHeld.Hold("audit", "a1", null, "person:x", List.of(), true),
                        new PlanHeld.Hold(
                                "host",
                                "h1",
                                SINCE,
                                "host:porelo-host",
                                List.of("lock", "down"),
                                false));
    }

    @Test
    void holds_porelo_did_not_say_are_never_read_as_none() {
        final PlanHolds.Reasons reasons = PlanHolds.of(free(new StartsHolds.Held.NotReadable()));

        assertThat(reasons.startsNothing()).as("the plan starts nothing").isTrue();
        assertThat(reasons.shown())
                .as("and says that the starts may be held")
                .extracting(PlanHeld::code)
                .containsExactly(PlanHeld.Code.STARTS_HELD);
    }

    @Test
    void every_reason_why_nothing_starts_is_shown_in_its_order() {
        final PlanHolds.Reasons reasons =
                PlanHolds.of(
                        new PlanHolds.Inputs(
                                held(emergency()),
                                true,
                                new PlanHolds.Usage.Unreadable(),
                                false,
                                false));

        assertThat(reasons.shown())
                .as("each reason by its code")
                .extracting(PlanHeld::code)
                .containsExactly(
                        PlanHeld.Code.STARTS_HELD,
                        PlanHeld.Code.VAULT_LOCKED,
                        PlanHeld.Code.USAGE_REACHED,
                        PlanHeld.Code.NO_DEPUTY,
                        PlanHeld.Code.RECORDS_UNREAD);
    }

    @Test
    void with_a_locked_vault_the_placements_rest_on_the_last_read_and_go_on_after_the_unlock() {
        placements.add("s1/repo", "repo");
        placed.decide(List.of(), Set.of(), PlanHolds.of(free()), Map.of(), Set.of());
        final Instant firstRead = clock.instant();
        final int reads = placements.reads;
        clock.advance(Duration.ofMinutes(5));

        final PlacedOffers.Decision locked =
                placed.decide(
                        List.of(candidate("o1", "s1")),
                        Set.of(),
                        PlanHolds.of(
                                new PlanHolds.Inputs(
                                        new StartsHolds.Held.None(),
                                        true,
                                        PlanHolds.Usage.NONE,
                                        true,
                                        true)),
                        Map.of(),
                        Set.of());

        assertThat(placements.reads).as("the board is not read while locked").isEqualTo(reads);
        assertThat(locked.stale()).as("the placements are the last read's").isTrue();
        assertThat(locked.placedAt()).as("said with its time").isEqualTo(firstRead);
        assertThat(offers(locked)).as("nothing starts while locked").isEmpty();
        assertThat(codes(locked))
                .as("the vault is the reason")
                .containsExactly(PlanHeld.Code.VAULT_LOCKED);

        final PlacedOffers.Decision unlocked =
                placed.decide(
                        List.of(candidate("o1", "s1")),
                        Set.of(),
                        PlanHolds.of(free()),
                        Map.of(),
                        Set.of());

        assertThat(unlocked.stale()).as("read anew after the unlock").isFalse();
        assertThat(offers(unlocked)).as("and the group goes on").containsExactly("o1");
    }

    private static PlanHolds.Inputs usage(final PlanHolds.Usage usage) {
        return new PlanHolds.Inputs(new StartsHolds.Held.None(), false, usage, true, true);
    }

    @Test
    void a_usage_limit_keeps_the_offers_of_its_agent_and_starts_those_of_another() {
        // Harm: an agent started against a provider that refuses it, or every agent stopped for
        // one agent's limit.
        placements.add("s1/repo", "repo");
        placements.add("s2/repo", "other");
        final Instant until = Instant.parse("2030-01-01T12:00:00Z");

        final PlacedOffers.Decision decision =
                placed.decide(
                        List.of(candidate("o1", "s1", "claude"), candidate("o2", "s2", "codex")),
                        Set.of(),
                        PlanHolds.of(
                                usage(
                                        new PlanHolds.Usage.Read(
                                                List.of(
                                                        new PlanHolds.Limit(
                                                                "claude", "anthropic", until))))),
                        Map.of(),
                        Set.of());

        assertThat(offers(decision)).as("the other agent's offer starts").containsExactly("o2");
        assertThat(decision.held()).extracting(PlacedOffers.HeldGroup::offer).containsExactly("o1");
        assertThat(decision.plan().startsNothing()).as("no plan-wide reason").isFalse();
        assertThat(decision.plan().shown())
                .singleElement()
                .satisfies(
                        held -> {
                            assertThat(held.code()).isEqualTo(PlanHeld.Code.USAGE_REACHED);
                            assertThat(held.text())
                                    .contains("claude")
                                    .contains("anthropic")
                                    .contains(until.toString());
                        });
    }

    @Test
    void
            an_unreadable_usage_answer_keeps_every_group_offer_and_a_blank_agent_is_kept_by_any_limit() {
        // Harm: a fail-open read starts agents whose limit Porelo could not say; an offer naming
        // no agent slips past a limit.
        placements.add("s1/repo", "repo");
        placements.add("s2/repo", "repo");

        final PlacedOffers.Decision unread =
                placed.decide(
                        List.of(candidate("o1", "s1", "claude"), candidate("o2", "s2", "codex")),
                        Set.of(),
                        PlanHolds.of(usage(new PlanHolds.Usage.Unreadable())),
                        Map.of(),
                        Set.of());
        assertThat(offers(unread)).as("nothing of a group starts").isEmpty();
        assertThat(codes(unread)).containsExactly(PlanHeld.Code.USAGE_REACHED);

        final PlacedOffers.Decision blank =
                placed.decide(
                        List.of(candidate("o1", "s1", " ")),
                        Set.of(),
                        PlanHolds.of(
                                usage(
                                        new PlanHolds.Usage.Read(
                                                List.of(
                                                        new PlanHolds.Limit(
                                                                "codex", "openai", null))))),
                        Map.of(),
                        Set.of());
        assertThat(offers(blank)).as("an offer naming no agent is kept").isEmpty();
    }

    @Test
    void a_deputy_that_is_not_live_keeps_every_group_offer() {
        // Harm: unattended work started while nobody answers for the person.
        placements.add("s1/repo", "repo");

        final PlacedOffers.Decision down =
                placed.decide(
                        List.of(candidate("o1", "s1")),
                        Set.of(),
                        PlanHolds.of(
                                new PlanHolds.Inputs(
                                        new StartsHolds.Held.None(),
                                        false,
                                        PlanHolds.Usage.NONE,
                                        false,
                                        true)),
                        Map.of(),
                        Set.of());

        assertThat(offers(down)).isEmpty();
        assertThat(codes(down)).containsExactly(PlanHeld.Code.NO_DEPUTY);
        assertThat(down.plan().startsNothing()).isTrue();
    }
}
