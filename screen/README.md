# Screen

The Porelo window's planning screen, the Flutter package `porelo_planning`: the board, a story, an issue, starting a
story's work and the reading choice, read from the planner through a client the window hands it. The window embeds it
by a Git ref and the path `screen`; it is no part of the planner's native executable, and Maven builds it only under
the root's profile `all`.

`PlanningBlock` is the screen as one building block of the window, over the contract `porelo_block`: the window draws
its entries with their counts and the count of reviews, keeps its place, an opaque text with a version, shows its pages
and runs its commands, and the block asks the window through `BlockHost` alone. A window that does not offer a function
leaves out what needs it and nothing else.

Given no client, the block makes its own, `LocalPlanner`: this account's planner, found by its address file, with its
user unit's start and restart and the install line. A test gives the block a client and no process is run.

A window client can mix in `PlanningTaskReports` to route `taskEvent` through the offer's original source, project
and story. Start returns only `PlanningTaskStarted(task, container)`; the first STARTED report binds the visible
machine name verbatim. Later reports must agree with that binding. The report keeps Porelo's
`PlanningTaskEnded(at, finished, why, answer, unpushed, landed, outcome)` unchanged.

`PlanningScreen` retains its `startTask` and `taskChanges` hooks on its boards for follow-up reading work. A window
using `ReadingDecision` without a screen sets those hooks on the board itself. `PlanningTaskChanges.stop` stops
the supplied runtime tasks without reporting task events. A late Start after cancellation goes directly to `stop`;
the planner has voided its offer and refuses reports for it.
