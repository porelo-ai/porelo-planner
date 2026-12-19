package org.fuin.porelo.planner.app;

import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.app.answers.CorrectionPreview;
import org.fuin.porelo.planner.app.answers.CorrectionSaved;
import org.fuin.porelo.planner.app.answers.LabelCall;
import org.fuin.porelo.planner.core.Corrections;
import org.fuin.porelo.planner.core.Operation;
import org.fuin.porelo.planner.core.Targets;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.core.WrittenVersions;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.RepositoryWarning;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.git.LogText;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * The corrections of a board's warnings: what one would write, written only after the person saw it
 * and confirmed it, each in its turn among the saves with the windows told of it.
 */
@Service
public class CorrectionService {

    private static final Logger LOG = LoggerFactory.getLogger(CorrectionService.class);

    private final Projects projects;

    private final ChangesRegistry changes;

    /**
     * Makes the service.
     *
     * @param projects the projects the planner plans
     * @param changes tells a followed project's windows of a save
     */
    public CorrectionService(final Projects projects, final ChangesRegistry changes) {
        this.projects = projects;
        this.changes = changes;
    }

    /**
     * Answers what the correction of one warning would write, writing nothing.
     *
     * @param name the project's checked name
     * @param asked the checked correction
     * @return the preview with its digest
     */
    public CorrectionPreview previewCorrection(final String name, final Corrections.Asked asked) {
        final Projects.Given given = projects.given(name);
        final Corrections.Preview preview;
        try {
            preview = given.work().gate().correctionPreview(asked);
        } catch (final UnsupportedOperationException e) {
            throw correctionNotOffered(name);
        }
        return new CorrectionPreview(
                preview.revision(),
                preview.digest(given.repository(), given.branch()),
                BoardSaves.targets(preview.targets()),
                asked.story() ? asked.id() : null,
                asked.story() ? null : asked.id(),
                null,
                asked.warning(),
                preview.from(),
                asked.choice(),
                List.of());
    }

    /**
     * Saves the correction of one warning whose preview the person confirmed, in its turn among the
     * project's saves, writing nothing for a stale, changed or repeated confirm; it writes no
     * state, so it stops no run. The project's windows are told of it.
     *
     * @param name the project's checked name
     * @param asked the checked correction
     * @param basis the versions the person saw
     * @param digest the preview's digest, checked for its form
     * @return the revision after the save and the versions of its targets
     */
    public CorrectionSaved saveCorrection(
            final String name,
            final Corrections.Asked asked,
            final Basis basis,
            final String digest) {
        final Projects.Given given = projects.given(name);
        try {
            final BoardService.Saved saved =
                    given.work()
                            .gate()
                            .inTurn(
                                    board -> SaveNames.items(board, java.util.Set.of(asked.id())),
                                    gate ->
                                            gate.correction(
                                                    asked,
                                                    basis,
                                                    digest,
                                                    given.repository(),
                                                    given.branch(),
                                                    (before, after) ->
                                                            new BoardService.Saved(
                                                                    after == null
                                                                            ? given.store().board()
                                                                            : after,
                                                                    after == null
                                                                            ? Map.of()
                                                                            : WrittenVersions.of(
                                                                                    before,
                                                                                    after,
                                                                                    Targets.of(
                                                                                            before,
                                                                                            new Operation
                                                                                                    .Correct(
                                                                                                    asked)),
                                                                                    basis))));
            LOG.info(
                    "Saved a correction of {} in project {} as revision {}",
                    LogText.of(asked.id()),
                    LogText.of(name),
                    LogText.of(saved.revision()));
            return new CorrectionSaved(saved.revision(), saved.versions());
        } catch (final StoreException.NotSavable e) {
            throw WorkRefusal.moveNotAllowed(
                    e.subject(), "", asked.choice(), String.valueOf(e.getMessage()));
        } catch (final UnsupportedOperationException e) {
            throw correctionNotOffered(name);
        } finally {
            changes.saved(name, given);
        }
    }

    /**
     * Answers the calls a repository's correction would make, writing nothing.
     *
     * @param name the project's checked name
     * @param asked the repository's correction
     * @return the preview with its digest
     */
    public CorrectionPreview previewLabels(final String name, final Corrections.Repository asked) {
        final Projects.Given given = projects.given(name);
        final Corrections.Labels preview;
        try {
            preview = given.work().gate().labelsPreview(asked);
        } catch (final UnsupportedOperationException e) {
            throw correctionNotOffered(name);
        }
        return new CorrectionPreview(
                preview.revision(),
                preview.digest(given.repository(), given.branch()),
                List.of(),
                null,
                null,
                asked.repository(),
                asked.warning(),
                "",
                "",
                preview.calls().stream().map(CorrectionService::labelCall).toList());
    }

    /**
     * Makes the calls of a repository's correction whose preview the person confirmed, and tells
     * the project's windows of it.
     *
     * @param name the project's checked name
     * @param asked the repository's correction
     * @param digest the preview's digest, checked for its form
     * @return the revision after the calls
     */
    public CorrectionSaved saveLabels(
            final String name, final Corrections.Repository asked, final String digest) {
        final Projects.Given given = projects.given(name);
        try {
            final Board saved =
                    given.work()
                            .gate()
                            .inTurn(
                                    board ->
                                            SaveNames.items(
                                                    board,
                                                    java.util.Set.of(
                                                            org.fuin.porelo.planner.store.Touched
                                                                    .labels(asked.repository()))),
                                    gate ->
                                            gate.labels(
                                                    asked,
                                                    digest,
                                                    given.repository(),
                                                    given.branch()));
            LOG.info(
                    "Set the labels of repository {} right in project {}",
                    LogText.of(asked.repository()),
                    LogText.of(name));
            return new CorrectionSaved(saved.revision().value(), Map.of());
        } catch (final StoreException.NotSavable e) {
            throw WorkRefusal.moveNotAllowed(e.subject(), "", "", String.valueOf(e.getMessage()));
        } catch (final UnsupportedOperationException e) {
            throw correctionNotOffered(name);
        } finally {
            changes.saved(name, given);
        }
    }

    private static LabelCall labelCall(final RepositoryWarning.Call call) {
        return new LabelCall(
                LabelCall.ActionEnum.fromValue(call.action().spelled()),
                call.label(),
                call.color(),
                call.description());
    }

    private static WorkRefusal correctionNotOffered(final String name) {
        return WorkRefusal.notOffered(
                name, "This planner offers no such correction of the warning.");
    }
}
