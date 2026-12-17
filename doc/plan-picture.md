# The plan

The plan shows when each agent builds which issue: a row for each agent, with a row below it for each of its
sub-agents, and time running from left to right. The planner computes the plan; the window only draws it.

## You want to see when all of it is built

Open Plan in the Porelo window. The line under the plan's name says when the last issue is built, and how many issues
lie on the critical path, the chain of issues that sets that end.

Each bar is one issue, in its agent's color, with its number, its title and, at its right end, its priority as a dot,
its size and its minutes. A sub-issue built first as a step of its issue stands on its issue's row before it.

| Mark | What it says |
|---|---|
| Hatched stretch | the lane waits for an issue on another lane |
| Solid line | an issue needs another one done first |
| Dashed line | an issue needs only a sub-issue of another, such as an agreed contract |
| Outlined bar | the issue lies on the critical path (check Critical path) |
| Red line | now |

Pointing at a bar shows a short tip. Zoom widens the time; dragging the chart moves along it.

## You want to read an issue

Select its bar. The issue opens in a panel over the chart's right side, as the board shows it; the chart stays where it
was. The line at the panel's top leads to the issue's story and, for a sub-issue, to its parent issue. Drag the panel's
left edge to widen it, or let it fill the page.

## You want a story built sooner

Check Story details: the table below the chart lists the stories in the plan's order, each with its duration, issues,
start, built end, and lanes with their waits; opened, a story lists its issues with their size and priority. Move a story up or down with its arrows. The window
sends the new order to the planner as the order of the plan's issues, each story's issues together, and the planner
lays the plan anew; the window draws its answer. An ended plan is shown, not
changed.

Story timeline shows a row for each story with a dot where it is built.

## You want to know whether the run keeps to its plan

Check Story timeline. When a story joins the running plan, its end is frozen as its baseline: a hollow mark on its row,
joined to the dot where it is built now by a red line when it is late and a green one when it is early. The difference
stands after the marks and beside the story's name; selecting that difference shows the plan's event that moved the
story last. Pointing at a story's marks names both ends, the difference and that event.

A bar edged dark is an issue at work, or pushed with its Build still running. A red corner at its right end says it has
run longer than the 80th percentile of its size, taken from the finished issues of its repository, or of the project
where its repository has fewer than five; its tip names both times.

Check Plan events to list the plan's changes below the chart, newest first, each with its revision, time, story and
issue, why it was made and what it changed. A change of the whole plan, such as a new story order, is listed once and
named "Whole plan". When the planner no longer keeps the first events, the list says from which revision it starts.

## When something is missing

- **No plan yet**: the view says so and offers Start work.
- **The planner does not answer**: the last plan stays, with the time it was read; Read again tries once more.
- **No events or durations**: when the planner cannot give one of them, the line above the plan says which; without
  the events no shift names its event, without the durations no issue is marked late.
- **A narrow window**: the plan is a list, each lane with its issues in time; a line opens its issue over the whole
  list, and closing it brings the list back.
