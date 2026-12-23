package org.fuin.porelo.planner.app.porelo;

import java.util.Collection;
import java.util.List;
import java.util.Objects;
import org.fuin.porelo.contracts.daemon.common.GatePush;
import org.fuin.porelo.contracts.daemon.common.Place;
import org.fuin.porelo.contracts.daemon.common.Right;
import org.fuin.porelo.planner.core.Role;
import org.fuin.porelo.planner.core.RunPlace;

/** The core's rights and places in the words of porelod's contract. */
public final class DaemonWords {

    private DaemonWords() {}

    /**
     * Gives a role's rights as porelod's Start takes them, the planner's own left out.
     *
     * @param rights the rights
     * @return Porelo's among them, in the same order
     */
    static List<Right> rights(final Collection<Role.Right> rights) {
        return rights.stream()
                .filter(Role.Right::porelos)
                .map(right -> Objects.requireNonNull(Right.of(right.word()), right.word()))
                .toList();
    }

    /**
     * Gives a run's place as porelod takes it.
     *
     * @param place the place
     * @return the same place
     */
    public static Place place(final RunPlace place) {
        final RunPlace.GatePush gate = place.gatePush();
        return new Place(
                gate == null ? null : new GatePush(gate.repository(), gate.name(), null),
                place.pullRequest(),
                place.ownPullRequest());
    }
}
