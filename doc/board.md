# The board

The board shows a project's stories in columns, from the first idea to done.

[![The board: the project's stories in columns by stage, each card with its priority and issues](images/planner-board.png){ width="400" }](images/planner-board.png)

*The board: stories by stage. Select the picture to see it in full size.*

## You want to see where each story stands

Open the board in the Porelo window. Each column is one stage:

- **Ideas, Analysis, Estimation, Backlog, Build and Done**, from left to right.
- **Each column holds the states of its stage**, such as Implementing, Reading and Reworking under Build.
- **Each card is one story.** It shows the story's name and priority, how many issues it has and how many of them are
  done.

A bar on each card shows the states its issues stand in, and a badge with each open state's icon counts its issues.
Below them the card says how many issues are still to build, of which sizes, and how much time that is by velocity.

## You want to know how much work is left in a story

Open a story. The line under its title says:

- how many of its issues are still to build, and of which sizes;
- how much time that is, as the pace of past work (its velocity) suggests;
- how many issues have no estimate yet, so the time is at least that much.

## You want to see only some stories

- **The filters** narrow the board to some stories, such as those with a blocked issue or those waiting for your
  review, or to one priority. The line above the columns says how many stories are shown.
- **The search** narrows it by words.

## You want to move a story or an issue

Drag its card onto a yellow box at the top of a column. The planner writes the move straight back to the project's
tracker, such as its GitHub project, so the tracker always shows the same.

- **Accept** takes a new story to Accepted. One without issues goes through a pre-analysis first, in which an assistant
  finds its first issues with you: the start of an assistant opens, filled in with the request to analyze that story,
  which you can change; a project can [set its own words](task-roles.md#the-words-a-pre-analysis-starts-with) for it.
  Once you start it, the story stands in the workflow's state for it, such as In Pre-Analysis, and **Open the
  terminal** on its card leads to its own assistant as often as you like. While that assistant cannot start yet, the
  card says why, with the button that helps where there is one. Once you agree to the issues, they and the story stand
  in Accepted; if you break off or the assistant ends without any, the story goes back to New. A story whose assistant
  this planner did not start stays there with a warning, and you move it back yourself. Cancel leaves the story in New.
- **Straight to Backlog** takes a story from any earlier state to Backlog, without the readiness check.
  A story with no issue left to build, one whose issues were all rejected included, is refused with the reason: it goes
  through **Accept** and its pre-analysis first.
- **Prepare finished** and **Prepare rejection** close a story as Finished or Rejected.
- **Reopen** takes a closed story back to New.
- **A working state's box** says what a drop there starts, such as **Start analysis**, and starts that work on the
  story. One whose name the window does not know shows the state's name.

The column's name and its boxes stay at the top while its cards scroll. A card let go anywhere else stays where it was.

## You want an agent to work on the board with you

Press the small robot above the table, **Start Assistant**, and write what to do, such as making stories of an idea or
tidying the backlog. It starts in the background: the form closes at once, a line above the board shows how far it is,
and once it is ready you open its terminal from there. The robot carries a mark meanwhile: a ring while it starts, a
green dot once it is ready, a red cross if it did not start. If it is refused, the line says why, and **See why** opens
the form again with what you typed. The agent talks with you in Porelo, writes on the board as you decide, and asks you
before it closes, moves or comments on anything. It starts no work. Where the project's `project.yml` does not release
the planner's tools yet, the window shows the lines to add.

## You want a reviewed story reworked

Drop the story from Review onto Reworking. The window asks for your findings and starts nothing while they are
blank. They replace each issue's Findings, one bullet a line, and are handed to the rework, which then goes back to Review and through
a reading, as after a reading's findings. A project with its own work rules allows this where its rework rule takes
from Review.

## You want to write a story or an issue

When you make an issue in the window, or an agent writes a story's or an issue's text, the planner checks only the
lines added or changed:

- **A line with a date is refused**, such as *Measured on 2026-11-26* or *November 26*: the text should say what is
  true now. The refusal names the part and the line, and nothing is written.
- **A line that names who asked for it is shown to you first**, such as *at the request of*: it is written once you
  confirm it.
- **A line the text held already is never checked**, so an old line does not stop an edit.

## You want an AI agent to work the board

While the window runs, an agent reads and changes the same stories and issues through `porelo-mcp planner`. Its
changes show on the board like your own. How to set it up: [Planner MCP](https://porelo-ai.github.io/mcp/planner-mcp/).

An agent that needs more than the reads give asks the planner a question in its own small language:
[asking the planner a question](query.md).

In detail: [how the planner works](how-it-works.md) and
[stories and issues in GitHub Issues](github-issues.md).
