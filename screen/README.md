# Screen

The Porelo window's planning screen, the Flutter package `porelo_planning`: the board, a story, an issue, starting a
story's work and the reading choice, read from the planner through a client the window hands it. The window embeds it
by a Git ref and the path `screen`; it is no part of the planner's native executable, and Maven builds it only under
the root's profile `all`.

`PlanningBlock` is the screen as one building block of the window, over the contract `porelo_block`: the window draws
its entries with their counts and the count of reviews, keeps its place, an opaque text with a version, shows its pages
and runs its commands, and the block asks the window through `BlockHost` alone. A window that does not offer a function
leaves out what needs it and nothing else.

Given no client, the block makes its own, `LocalPlanner`: a machine's planner, reached over the window's connection
(`BlockHost.connect`) to its socket, with its user unit's start and restart and the install line, run and typed on
that machine. A test gives the block a client and no process is run.

The screen starts no task and reports none: the planner starts the tasks of an order it took and follows them in
Porelo, and its answer names each start. Where a start waits for the person's key, the screen has the window's
`certify` make that start's key, on the machine that carries the project, and once the planner took a plan's release it
has `certify` make the plan's keys the same way; a discussion asks the window's form `chooseDiscussion` for its agent and model
before the planner is asked. `PlanningTaskChanges` opens a task the window lists and says why one cannot be opened.
