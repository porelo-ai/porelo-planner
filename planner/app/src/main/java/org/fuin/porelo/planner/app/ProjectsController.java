package org.fuin.porelo.planner.app;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.contracts.planner.OpenAnalysis;
import org.fuin.porelo.contracts.planner.ProjectRow;
import org.fuin.porelo.planner.analysis.Open;
import org.fuin.porelo.planner.app.mock.MockMode;
import org.fuin.porelo.planner.core.porelo.ProjectRule;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.WebRequest;

/** Lists the projects Porelo lists for the person, planned here or not. */
@RestController
public class ProjectsController {

    /** What the mock mode lists, so the window's tests meet the states a person meets. */
    private static final List<ProjectRow> MOCK_ROWS =
            List.of(
                    row("any", "open", 1, 0, null, null),
                    // A second open project, so the window's tests meet one shown and one not.
                    row("other", "open", 0, 0, null, null),
                    row("elsewhere", "elsewhere", null, null, "mock-host", null),
                    row("later", "unknown", null, null, null, null));

    private final ProjectRule rule;

    private final PlannedProjects planned;

    private final WorkService work;

    private final HeldSavesOf held;

    private final OpenAnalysesOf analyses;

    private final @Nullable MockMode mock;

    /**
     * Makes the controller.
     *
     * @param rule decides which projects this planner plans
     * @param planned opens what the rule plans
     * @param work reads what asks the person in an open project
     * @param held gives each project the saves its outbox keeps for the person
     * @param analyses gives each project its open analyses
     * @param mock present only in the mock mode, which reaches no Porelo and lists three projects
     *     of its own
     */
    ProjectsController(
            final ProjectRule rule,
            final PlannedProjects planned,
            final WorkService work,
            final HeldSavesOf held,
            final OpenAnalysesOf analyses,
            final @Nullable MockMode mock) {
        this.rule = rule;
        this.planned = planned;
        this.work = work;
        this.held = held;
        this.analyses = analyses;
        this.mock = mock;
    }

    /**
     * Answers every project Porelo lists, in its order, with an entity tag of the rows; a request
     * that holds the same rows is answered 304 with no body.
     *
     * @param request the request, which tells whether the caller's rows are still the current ones
     * @return one row each, or null when the caller's are current
     * @throws Refusal ProjectsNotAnswered while Porelo has not listed the projects yet
     */
    @GetMapping("/projects")
    public @Nullable List<ProjectRow> getProjects(final WebRequest request) {
        final List<ProjectRow> rows = new ArrayList<>();
        if (mock != null) {
            rows.addAll(MOCK_ROWS);
        } else {
            if (!rule.answered()) {
                throw new Refusal(
                        "ProjectsNotAnswered",
                        HttpStatus.SERVICE_UNAVAILABLE,
                        "Porelo has not listed the projects yet; ask again.",
                        Map.of());
            }
            for (final ProjectRule.Standing standing : rule.standings()) {
                rows.add(row(standing));
            }
        }
        return request.checkNotModified(tag(rows)) ? null : rows;
    }

    /** The rows' tag: equal rows give an equal tag, any change of a row another. */
    private static String tag(final List<ProjectRow> rows) {
        try {
            final byte[] digest =
                    MessageDigest.getInstance("SHA-256")
                            .digest(AnswerJson.write(rows).getBytes(StandardCharsets.UTF_8));
            return "\"" + HexFormat.of().formatHex(digest, 0, 16) + "\"";
        } catch (final NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is part of every Java platform", e);
        }
    }

    private ProjectRow row(final ProjectRule.Standing standing) {
        final String name = standing.name();
        return switch (standing) {
            case ProjectRule.Standing.Elsewhere elsewhere ->
                    row(name, "elsewhere", null, null, elsewhere.host(), null);
            case ProjectRule.Standing.Unknown unknown ->
                    row(name, "unknown", null, null, null, null);
            case ProjectRule.Standing.NoRepository noRepository ->
                    row(name, "noRepository", null, null, null, null);
            case ProjectRule.Standing.Planned here -> {
                final PlannedProjects.State state =
                        planned.state(name).orElse(PlannedProjects.State.OPENING);
                yield switch (state) {
                    case OPEN ->
                            row(
                                    name,
                                    "open",
                                    count(
                                            () ->
                                                    work.itemsAskingPerson(name)
                                                            + HeldSaveLines.count(
                                                                    name, held.of(name))),
                                    count(() -> work.runsAtWork(name)),
                                    null,
                                    open(name));
                    case OPENING -> row(name, "opening", null, null, null, null);
                    case VAULT_LOCKED -> row(name, "vaultLocked", null, null, null, null);
                    case UNREADABLE -> row(name, "unreadable", null, null, null, null);
                };
            }
        };
    }

    /**
     * A count from the project's work record and its outbox, or none while either cannot be read;
     * the row is open all the same.
     */
    private static @Nullable Integer count(final java.util.function.IntSupplier counted) {
        try {
            return counted.getAsInt();
        } catch (final RuntimeException e) {
            return null;
        }
    }

    /** The project's open analyses, or none told while they cannot be read. */
    private @Nullable List<OpenAnalysis> open(final String name) {
        try {
            final @Nullable List<Open> open = analyses.openAnalyses(name);
            return open == null ? null : open.stream().map(AnalysisAnswers::open).toList();
        } catch (final RuntimeException e) {
            return null;
        }
    }

    private static ProjectRow row(
            final String name,
            final String state,
            final @Nullable Integer needsYou,
            final @Nullable Integer atWork,
            final @Nullable String host,
            final @Nullable List<OpenAnalysis> analyses) {
        return new ProjectRow(
                name,
                state,
                AnswerValues.whole(needsYou),
                AnswerValues.whole(atWork),
                host,
                analyses);
    }
}
