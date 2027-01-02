# The plan

The plan shows when each agent builds which issue: a row for each agent, with a row below it for each of its
sub-agents, and time running from left to right. The planner computes the plan; the window only draws it.

## You want to see every plan of the machine

Open Plans under the machine in the Porelo window; the row carries how many plans the machine's planner keeps. The page
lists each plan of every project planned there: running, drafted and ended. A row says the plan's project, its stories
and issues, how many are built, since when it runs and when it ends, and for a running plan how much of its time and of
its tokens it used; a draft says its open checks or that it is ready to release.

All, Running, Drafts and Ended show the plans of one state. The filter keeps the plans in which every word occurs, in
their name, project, or a story's number or title. The sort, by state, name, project or end, is kept for the machine.
The fold of a row shows its stories, its lanes with the most sub-agents each, and its bounds.

Open shows a running or ended plan in the plan view, and a draft with its issues and open checks. Release releases a
draft whose checks are settled and names each story or issue of no story the planner did not order; New plan makes an
empty draft and opens it; Delete the draft, in a draft's menu, deletes it once you confirm it. While a check of a draft
is open, Release shows the checks instead. Plans need the Matrix homeserver on the machine: without it the
page lists no plan and opens the machine's Installation entry, where you install it, and the plans kept from before are
there again afterwards. A planner that does not answer is said, never shown as a machine without plans.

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
| Short hatched mark | the issue has no time; its words say why: no estimate, or it waits for something open |
| Red line | now |

The plan ends when you end it, when all its issues stand in review or are closed, or at its end time, whichever comes
first. Its tasks at work go on; nothing more of it starts.

Pointing at a bar shows a short tip. Zoom widens the time; dragging the chart moves along it.

## You want to see what the plan's deputy did

Where the project's work rules name a deputy's role, the chart's first row is the plan's deputy. A bar shows each time
it ran, and a gap a time it did not. In the bar, a white dot is an answer it gave for an issue and an orange diamond a
task it reported; pointing at one says when, which issue and what the deputy did. Select a mark to open its issue, also
one that left the plan since. The list of a narrow window has no such row.

While something keeps the plan from starting work, such as a hold on the account's starts, lines above the chart begin
with "The plan starts nothing now:" and say why.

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
  at the plan's last analysis, and at 4 before one. A task offered from then on runs at most that many at once; one
  offered before keeps its number.
- **WIP limit, end and usage**: WIP, end, usage asks for the most tasks at work at once, when the plan ends at the
  latest, and the most tokens in total; a field left as it is is not sent.
- **Undo the last change**: sends back what stood before it, as a change of its own. A removal is not undone.

When the plan changed since the window read it, the change is not made: the line under the toolbar names the change
and why, and the plan is drawn as the planner holds it now.

## You want to compare other inputs for the plan

A variant is a copy of a running plan's inputs under a name, with the ends they give. Open Variants above the chart,
name one and choose Keep present inputs; a plan keeps at most 10. The table shows when each story ends by the estimates
and, below it, with every issue at the 80th percentile of its size: first in the plan as it runs, then in each variant.
Select a variant's name to see beside its kept ends those its inputs give now. Take over makes its inputs the plan's
once you confirm it, and the planner lays the plan anew; the variant stays until you remove it. When the plan ends, its
variants go with it.

## You want issues for a plan of their own

Add stories lists the board's stories and their issues; issues of no story stand in a group No story, last. At first it
shows what is ready for a plan: the issues a draft can release. Not built yet and Everything show the others too, each
with why it cannot be planned, and those cannot be picked. Every word you type must occur in a story's number or title
or in an issue's number, title or text, also as a part of a word; the lists of repositories and priorities narrow it
further. Select an issue to read its state, what must be true and what it waits for; where it waits for an issue that
is not picked, the yellow box offers to pick that one too. A story's checkbox picks its ready issues that are shown.
The picks stay while the words change, and Clear all drops them. Add makes a new draft of them, a plan of its own in
the making, and the window shows it instead of the plan; a project without a plan offers the same picker.

A draft without a name is called by the day and time it was made, such as Draft of Dec 22, 11:21.

An empty draft shows an example of a plan. From its first issue on, a draft shows its own plan in the picture a running
plan has: each issue in its agent's row with the time a release now would give it. The planner lays it anew with each
issue you add or take out, and nothing runs or is written for it. An open check does not stop it. An issue without an
estimate, or one that waits for an issue outside the draft, stands in its agent's row after the last bar, marked with
why it has no time; taking in the issue it waits for gives it one. A story's end counts only what is estimated. The
picture of a draft is read, not dragged; order, sub-agents and bounds are set once the plan runs.

Above the picture stand the open checks the planner names, those of one kind in one box with the number of their issues,
and below it the draft's issues by story, the issues of no story in a group No story of their own. A check is an issue
not on the board or not in its story, one outside the backlog, one without an estimate, one waiting for an issue not
built that no plan holds, and one a running plan holds. Unfold a box to see its issues. Settle each check the way the
planner offers: take in the issue it waits for, or leave the checked issue out, one by one or all of a box at once. Add
stories and issues adds to the draft. Removing a story or an issue takes a sub-issue's issue and its steps with it and
leaves the board as it is; you are asked once first where more issues go than you chose or another issue of the draft
waits for one that goes. Release can be pressed once the draft holds an issue and no check is open; it leaves the
running plan as it is and names what became of each story's order, an issue of no story as not ordered.

## You want to know whether the run keeps to its plan

Check Story timeline. When a story joins the running plan, its end is frozen as its baseline: a hollow mark on its row,
joined to the dot where it is built now by a red line when it is late and a green one when it is early. The story's
number and the difference stand after the marks, or before them where the chart's right edge leaves no room; where
neither side has room, they stand at the right edge over the story's own line, shortened with an ellipsis where they are
wider than the chart. A story without an end forecast says so in the same place. The difference also stands beside the
story's name; selecting it there shows the plan's event that moved the story last. Pointing at a story's marks names
both ends, the difference and that event.

A bar edged dark is an issue at work, or pushed with its Build still running. A red corner at its right end says it has
run longer than the 80th percentile of its size, taken from the finished issues of its repository, or of the project
where its repository has fewer than five; its tip names both times.

Check Plan events to list the plan's changes below the chart, newest first, each with its revision, time, story and
issue, why it was made and what it changed. A change of the whole plan, such as a new story order, is listed once and
named "Whole plan". When the planner no longer keeps the first events, the list says from which revision it starts.

## You want to know what happened while you were away

The line above the plan's picture says it: how many things wait for you, how many tasks stopped, what was decided, what
landed, and whether the planner itself did not run. Unfold it for each event with its time, story and issue, who made it
and why; an order names the work rule it was made under. What waits for you stands first. Below it stand the tokens the
plan's tasks used so far, over the whole plan, and how early or late each story is against its plan. Mark as read keeps
your place, so the line then tells only what is new, and no longer what you marked while it still waited for you. When
the planner no longer keeps the first events, the line says so and starts with the oldest it has.

## When something is missing

- **No plan yet**: the view says so and offers Start work.
- **The planner does not answer**: the last plan stays, with the time it was read; Read again tries once more.
- **No events or durations**: when the planner cannot give one of them, the line above the plan says which; without
  the events no shift names its event, without the durations no issue is marked late.
- **A narrow window**: the plan is a list, each lane with its issues in time; a line opens its issue over the whole
  list, and closing it brings the list back. An issue without a time stands last in its lane, with why. In a running
  plan, a line's menu moves its issue one place up or down among the issues of its lane, or removes it, asking first
  as the bar's menu does, and each lane's head sets its sub-agents; a refusal's words stand above the list. A draft
  and an ended plan show the same list without these.
