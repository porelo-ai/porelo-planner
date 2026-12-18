package org.fuin.porelo.planner.app;

import java.util.List;
import tools.jackson.databind.JsonNode;

/** The kinds of saves held and sent beside each other, each with the store's method it goes to. */
enum SaveKind {
    /** A person's edit of an issue's fields, written while its caller waits. */
    EDIT("an edit", "write") {
        @Override
        WritePathRig.Call prepare(final WritePathRig rig, final int at) {
            return size(rig, rig.issuesOf(11 + at).getFirst());
        }
    },
    /** A new issue in a story, written while its caller waits. */
    CREATE("a create", "write") {
        @Override
        WritePathRig.Call prepare(final WritePathRig rig, final int at) {
            final String story = WritePathRig.story(21 + at);
            final String body =
                    "{\"repository\":\"example-app\",\"title\":\"Made\",\"mustBeTrue\":"
                            + "\"It works.\",\"size\":\"S\",\"story\":\""
                            + story
                            + "\",\"seen\":"
                            + rig.seen(List.of(story))
                            + "}";
            return () -> rig.call("POST", "/issues", List.of(), body);
        }
    },
    /** An issue's move, queued and written by the project's worker. */
    MOVE("a move", "write") {
        @Override
        WritePathRig.Call prepare(final WritePathRig rig, final int at) {
            return move(rig, rig.issuesOf(31 + at).getFirst());
        }
    },
    /** What a task hands back for the issues of its story. */
    STAGE_RESULT("a stage result", "saveResult") {
        @Override
        WritePathRig.Call prepare(final WritePathRig rig, final int at) throws Exception {
            return WritePaths.stageResult(rig, "build" + at, 41 + at);
        }
    },
    /** A correction of a story's warning, confirmed by a person. */
    CORRECTION("a correction", "write") {
        @Override
        WritePathRig.Call prepare(final WritePathRig rig, final int at) throws Exception {
            final String body = WritePaths.corrected(rig, WritePaths.unprioritized(at));
            return () -> rig.call("POST", "/corrections", List.of(), body);
        }
    };

    private final String words;

    /** The store's method a save of this kind is handed to first. */
    final String method;

    SaveKind(final String words, final String method) {
        this.words = words;
        this.method = method;
    }

    /**
     * Makes ready a save of this kind.
     *
     * @param rig the rig
     * @param at 0 or 1: each of its own story, which no other kind's save touches
     * @return the save
     */
    abstract WritePathRig.Call prepare(WritePathRig rig, int at) throws Exception;

    /** An edit of an issue's size. */
    static WritePathRig.Call size(final WritePathRig rig, final String id) {
        final String body = "{\"size\":\"L\",\"seen\":" + rig.seen(List.of(id)) + "}";
        return () -> rig.call("PUT", "/issues/{id}/fields", List.of(id), body);
    }

    /** A move of an issue, to its save's end; fails when it does not stand. */
    static WritePathRig.Call move(final WritePathRig rig, final String id) {
        final String body = WritePaths.moves(List.of(id));
        return () -> {
            final JsonNode end = rig.ended(rig.call("POST", "/states", List.of(), body));
            if (!end.path("state").asString().equals("SAVED")) {
                throw new AssertionError("The move did not stand: " + end);
            }
        };
    }

    @Override
    public String toString() {
        return words;
    }
}
