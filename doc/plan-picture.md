# The plan

The plan shows when each agent builds which issue: a row for each agent, with a row below it for each of its
sub-agents, and time running from left to right. The planner computes the plan; the window only draws it.

## You want to see every plan of the machine

Open Plans under Planning in the Porelo window; the row carries how many plans the machine's planner keeps. The page
lists each plan of every project planned there: running, drafted and ended. A row says the plan's project, its stories
and issues, how many are built, since when it runs and when it ends, and for a running plan how much of its time and of
its tokens it used; a draft says its open checks or that it is ready to release.

All, Running, Drafts and Ended show the plans of one state. The filter keeps the plans in which every word occurs, in
their name, project, or a story's number or title. The sort, by state, name, project or end, is kept for the machine.
The fold of a row shows its stories, its lanes with the most sub-agents each, and its bounds.

Open shows a running or ended plan in the plan view. Release releases a draft whose checks are settled, and New plan
makes a draft, where the planner offers drafts; the planner says when it does not. While a check of a draft is open,
Release shows the checks instead. On a computer of the minimal installation the page lists no plan and names the step to
the full installation; a planner that does not answer is said, never shown as a machine without plans.

## You want to see when all of it is built

Open a plan from Plans in the Porelo window. The line under the plan's name says when the last issue is built, and how
many issues lie on the critical path, the chain of issues that sets that end.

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

## You want to change the plan

The window computes nothing itself: each change below is sent to the planner, which lays the plan anew, and the
window draws its answer. An ended plan is shown, not changed.

- **Move an issue**: drag its bar onto another bar of a row; it goes before that bar in the plan's order, or after the
  row's last bar when dropped right of it. The planner still chooses the lane. A sub-issue's step moves with its issue.
- **Take an issue or a story out**: open the bar's menu with the right mouse button and choose Remove issue or Remove
  whole story; an issue of no story offers the issue alone. With Story details checked, each row has the same
  button. When an issue left in the plan waits for what goes, the window names it and asks first.
- **Sub-agents**: the minus and plus beside a lane set its sub-agents; plus stops at the most the lane's agent named
  at the plan's last analysis, and at 4 before one.
- **WIP limit, end and usage**: WIP, end, usage asks for the most tasks at work at once, when the plan ends at the
  latest, and the most tokens in total; a field left as it is is not sent.
- **Undo the last change**: sends back what stood before it, as a change of its own. A removal is not undone.

When the plan changed since the window read it, the change is not made: the line under the toolbar names the change
and why, and the plan is drawn as the planner holds it now.

## You want issues for a plan of their own

Add stories opens a word search over the board's stories and their issues; every word must occur in a story's number,
title or issues. Issues of no story stand in a group No story of their own. Pick a story whole or issue by issue; the
picks stay while the words change, and Clear all drops them. Add puts them into the project's draft, which the planner
places on the lanes of their repositories' agents, hatched as not analyzed, and the window shows instead of the plan.
Show the plan and Show the draft switch between both; Release the draft makes it a plan of its own and leaves the
running plan as it is. A planner that keeps no draft offers no Add stories.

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
