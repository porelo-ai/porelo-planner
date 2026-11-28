# The board

The board shows a project's stories in columns by stage, from the first idea to done: Ideas, Analysis, Estimation,
Backlog, Build and Done. Each column holds the states of its stage, such as Implementing, Reading and Reworking under
Build, and each state the stories in it.

[![The board: the project's stories in columns by stage, each card with its priority, open issues and time left](images/planner-board.png){ width="400" }](images/planner-board.png)

*The board: stories by stage. Select the picture to see it in full size.*

- **A card is one story**: its name, its priority, small counters for what its issues are waiting for, how many
  issues are still open and of which sizes, the time left as the past work's pace (its velocity) suggests, and how
  many of its issues are done.
- **Above the columns** the board says how many stories it shows, how many issues are still to build and how much
  time is left by velocity, and how many issues have no estimate yet, so that time is a lower bound.
- **The filters** narrow the board to some stories or to one priority, and the search narrows it by words.

Where a story stands, and which of its issues are still open, is read from the project's tracker, such as its GitHub
project; a move made on the board is written straight back there.
