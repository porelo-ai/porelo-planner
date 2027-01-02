# Task roles in the work rules

Every task the planner starts takes a role, and every rule in `stories/work.yml` names the role it offers. The planner
knows no role by its name: a rule names only a role its own file defines. A project a tracker keeps, whose default
branch has no `stories/work.yml`, takes the work rules the planner carries, which define their own roles the same
way. This page shows how to write a role. What each right allows is defined by Porelo, on its page on
[the parts of a start](https://porelo-ai.github.io/core/rights/#the-four-parts-of-a-start).

## What a role is

A role has a name, a way its task ends, and the parts of a start that Porelo takes. Porelo knows no role by its name:
the planner hands it only the parts.

- **`end`**: `push` pushes work, `findings` reports findings, `points` gives points at the place the task works at,
  `result` hands back a result.
- **`workspace`**: `own`, `foreign` (another task's work), `readOnly`, `allRepositories` or `none`.
- **`readLanded`**: whether the task also reads the forwarded work of the tasks whose build it reads; `false` when
  absent. Only for a role with `readLanded: true` does a start name the task whose build is read; a role at another
  task's work reads that work through its place. Such a role takes the workspace `own`, a clone that fetches the
  landed work, and is kept from pushing by not holding `push`: `readOnly` and `allRepositories` show main without
  `.git`, so landed work cannot be read there.
- **`projectServices`**: whether the task has the project's services; when absent, `true`, except at `foreign`, where
  it is `false`.
- **`rights`**: a list of Porelo's words, and `decide` and `plan`, the planner's own. No role loads with an empty list.
- **`tools`**: what the role's tasks may call of the project's services and outside MCP servers, as
  [the tools of a role](#the-tools-of-a-role) shows; when absent, nothing.

`end`, `workspace` and `rights` are required. Where a role's findings go:

- **At another task's work**, they stand at that place, in threads there, so the role needs `openThreads`.
- **Elsewhere**, the role says them in its answer.

## The roles section

Roles stand under `roles:`, and each rule offers one role by `role:`; a role no rule offers still loads.

- **A rule whose role reads** (end `findings` or `points`) names `blocked`, a working state whose own role pushes
  work, and no `then`: a clean reading moves its issues to `done`.
- **A rule whose role does not read** names no `blocked`; the `then` of a rule whose role pushes work leads to a rule
  whose role reads.
- **A rule with a `result`** names no `then` and no `blocked`.
- **A tester or screener reads instead of the reviewer** when the reading rule names that role.
- **A rework rule that also takes from Review sends reviewed work back**: the window asks for your findings where a
  reading rule's `blocked` names the state the story is dropped on and its issues stand outside that reading, as in
  Review, which the rework rule's `from` names. Your findings replace each such issue's Findings, one bullet a line,
  as a reading's do, and are handed to the task as a reading's are; the rework then ends in `done` and goes on to
  `then`, as after a reading. The rules the planner carries do this, as
  `from: [Reading, Review]` on Reworking; a project with its own `stories/work.yml` names Review there or leaves it
  out.

```yaml
roles:
  author: {end: push, workspace: own, rights: [push, reply]}
  reviewer: {end: points, workspace: foreign, rights: [reply, openThreads]}
  tester: {end: findings, workspace: foreign, rights: [openThreads, report]}
  screener: {end: points, workspace: foreign, rights: [reply, openThreads, reject]}
work:
  Building:
    from: [Backlog]
    done: Review
    then: Reviewing
    per: repository
    modes: [UNATTENDED]
    order: "Build {issues} of {story}."
    models: {claude: claude-opus-5-5}
    role: author
  Reviewing:
    from: [Building, Reworking]
    done: Review
    blocked: Reworking
    per: repository
    modes: [UNATTENDED]
    order: "Review what {tasks} made for {issues}."
    models: {claude: claude-opus-5-5}
    role: reviewer
  Reworking:
    from: [Reviewing, Review]
    done: Review
    then: Reviewing
    per: repository
    modes: [UNATTENDED]
    order: "Fix what was found in {issues} of {story}."
    models: {claude: claude-opus-5-5}
    role: author
```

| Role | End | Workspace | Services | [Rights](https://porelo-ai.github.io/core/rights/#the-four-parts-of-a-start) |
|---|---|---|---|---|
| author | push | own | yes | push, reply |
| reviewer | points | foreign | no | reply, openThreads |
| tester | findings | foreign | no | openThreads, report |
| screener | points | foreign | no | reply, openThreads, reject |

In an order, `{issues}` names the task's issues and `{story}` its story. Below the order the task is given each issue's
title and whole text. Issues whose texts together exceed 64 KiB are not started as one task, and the refusal says so.

## The tools of a role

The optional key `tools` names, for a service the project's file lists as signed or an outside MCP server it names,
what the role's tasks get of it, with the keys of a release in the project's file:

```yaml
  reader: {end: findings, workspace: own, readLanded: true, rights: [report], tools: {planner: {access: read}}}
```

- **`tools`** lists tools by name, **`patterns`** by regular expressions that match the whole name, and **`access`**,
  `read` or `write`, takes every tool the service gives that access.
- **`resources`** and **`prompts`** each take `names` and `patterns`; **`sampling: true`** lets the server ask the
  task's model for an answer.
- **A role without `tools` gives its tasks no tool**, never all the project releases. The person's
  assistant is no role: it names its eleven operations itself.
- **A role at another task's work names no tools**: a call could lead that work out, as the project's services could.
- **The project has to release what a role names**, by name or by pattern where the role names a tool so. Under a
  release by `access` alone a tool named is refused, so a project that gives a plan's deputy or its assistant their operations lists
  them by name beside `access: read`.

The planner checks the form alone; what a pattern matches and what the project releases is Porelo's to judge. Before
work is ordered, a plan is released or an analysis is started, again or extended, the planner asks Porelo about each
role with tools the work uses, those of its readings and reworks and of a plan's deputy and assistant among them. What the project does not release refuses
the call as `ToolNotReleased`, naming the role, the server and the first entry not released, or the server alone where
the project does not list it. Where Porelo did not judge the tools, the refusal names the role and says why. A project's
file changed later is judged again at each start, and an issue whose start is refused asks the person.

## A plan's deputy

A role with the right `decide` is that of a plan's deputy, which answers in its own plan what is a deputy's to answer.
The planner alone judges `decide` and never names it to Porelo. Such a role hands back a result, so it holds
`report`, has no workspace, and holds neither `push` nor `start`. It names under `tools` the operations of the planner
it works with: `getPlanWatch` and `getPlanWork` by name or by an access, `answerNeedsYou` and `reportTask` by name or by
`access: write`; a pattern does not count, and a role without one of them does not load. `getPlanWatch` says what the
plan's tasks do, `getPlanWork` which issues ask, the cause where a start or a stop was refused, and what the deputy
may answer to each:

```yaml
  deputy:
    end: result
    workspace: none
    rights: [report, decide]
    tools:
      planner: {access: read, tools: [answerNeedsYou, reportTask]}
```

The project's file has to list the planner as signed and release those operations in the same form. A plan's release
asks Porelo so and is refused as `ToolNotReleased` where one is missing, and before each start of a deputy the planner
asks again; what is missing then stands beside the plan's deputy, and none starts.

Without such a role in the work rules no deputy starts. With it, a plan has one while the person has it switched on, at
its release or later, as [how it works](how-it-works.md#a-plans-deputy) says; no task can switch it. Of several roles
with `decide` the first by name is the deputy's.

The optional key `deputy` of `stories/work.yml` bounds what it may repeat and how long it may be silent,
and names the agent it runs with:

```yaml
deputy: {retries: 1, interval: 10, agent: claude, model: claude-opus-5-5}
```

- **`retries`** is how often the deputy may give each answer that has work done again (`RETRY_START`, `OFFER_REWORK`
  and `RETURN_TO_WORKING`, each counted by itself) for an issue in one plan before the issue is the person's: 0 to 3,
  and 1 when absent.
- **`interval`** is how often the deputy reads the plan's watch, in whole minutes: 1 to 60, and 10 when absent. One
  silent for more than two intervals is stopped and replaced, and a deputy starts at most once an interval.
- **`agent`** and **`model`** are the agent program and the model its start names, both or neither, as for a lane of an
  analysis. Absent, the start names neither: Porelo then picks the agent where one alone is signed in and refuses the
  start where several are, since a deputy works in no repository whose settings could name one. The planner does not
  judge the two: what Porelo refuses stands beside the plan's deputy, and the plan goes on. Changed, they hold from the
  deputy's next start, and one that runs goes on as it is.

A wrong value or an unknown key is a fault of the load: the built-in retries and interval hold, and the start names no
agent.

**What the deputy may answer** goes by the reason the issue asks for; every reason not named here is the person's and
is refused with `PersonOnly`:

| Reason | Answers |
|---|---|
| `START_REFUSED`, where Porelo refused the start | `RETRY_START`, `LEAVE` |
| `BLOCKING_FINDINGS` | `OFFER_REWORK`, `LEAVE` |
| `ROUND_LIMIT` | `OFFER_REWORK`, `LEAVE` |
| `INVALID_FINDINGS` | `LEAVE` |
| `FAILED` | `RETURN_TO_WORKING`, `LEAVE` |
| `UNPUSHED` | `RETURN_TO_WORKING`, `LEAVE` |

- **`RETRY_START`** takes the refusal off the offer, so the plan starts it again. It answers for every issue of the
  offer, counts for each, and is refused where one of them is used up or the person's. A start of which nobody knows
  whether it happened, and one the planner itself did not make, is the person's: no answer to it is taken, `LEAVE`
  included. The start of a task that runs with the person is theirs to press again, so it can only be left.
- **`OFFER_REWORK`** sends a stopped reading to its rework with its findings, as the person's choice does. Where the
  rounds are used up it grants exactly one reading more, so `retries` bounds those too.
- **`RETURN_TO_WORKING`** offers the issue's work again in the state its failed task worked it in, with that task's
  settings. The issue stands there still, so nothing is written to the tracker. It grants no reading: a
  reading that failed is read again with its counts as they were, while one is left; any other issue whose reading waits
  for a choice is the person's.
- **Work a task left unpushed goes on in that task**, whether it finished (`UNPUSHED`) or failed (`FAILED`); a failed
  task that left none is followed by a new one, and a failed reading, which delivers its answer alone, is read again
  whatever its checkout holds. `RETURN_TO_WORKING` keeps the ended task as the last build of every issue it worked and
  offers them together, counted for each, so the same task starts again in its own work while it stands; once it is gone
  the person is asked. It is the person's where one of those issues is used up, asks for something else or is the
  person's, and where the task ran attended, since such a task takes no order. Where a person pushes what a finished
  task left instead, the issue goes on as after any finished task once all of it landed: nothing is left in the task
  and its last push is what landed. Until then it goes on asking.
- **`LEAVE`** leaves the issue to the person: it goes on asking, and the deputy answers it no more until it asks anew.
- **A plan that reached a usage bound of its own** starts nothing, so it takes `LEAVE` alone; every other answer is
  refused with `PlanNotRunning` and counts nothing.
- **A task that handed in no work** (`NOTHING_PUSHED`) asks the person alone: it finished, left nothing unpushed, and
  the gate knows of no push of it. Its issue stays where it was worked, and the agent's words stand with the end.
- **The person's alone** is also an issue a person works, one that no longer stands where its task worked it, and one
  of a run that was stopped or halted. `NEXT_STEP_UNAVAILABLE` is the person's whole, since the record does not tell a
  step the run could not take from one that followed somebody's move.

The optional key `watch` bounds how long a task of a running plan may be silent before the plan's watch names it
`STALLED`, and how many tasks the plan's deputy may have stopped:

```yaml
watch: {factor: 3, stopsPerHour: 3}
```

- **`factor`** is how many times its issues' estimates together a task may show no sign of work: 1 to 10, and 3 when
  absent. A wrong value or an unknown key is a fault of the load, and 3 holds.
- **`stopsPerHour`** is how many tasks of one plan are stopped on the deputy's reports within an hour: 1 to 20, and 3
  when absent. A report past it stops nothing and asks the person instead. A wrong value is a fault of the load, and 3
  holds.

**A task acts on a plan only by the offer the planner started it for.** The planner looks up the key under which Porelo
lists the calling task, never its name alone, and takes role and plan from the offer that task works for now; a task
that runs again for a rework keeps its first key and works for the rework's offer. A task of another plan, one started
by hand and one whose offer ended, was stopped or was taken back are refused with `NotThisPlan`, one whose role lacks
the right with `NeedsRight`, and while Porelo's list cannot be read every such call is refused with `TasksUnreadable`.
The person's calls are not judged so.

## A plan's assistant

A role with the right `plan` is that of a plan's assistant, which watches its own plan and answers the persons in the
plan's chat. The planner alone judges `plan` and never names it to Porelo. Such a role hands back a result, so it holds
`report`, and no work rule may name it, since it works on no issue: such a rule does not load. It names under `tools`
the operations of the planner it works with: `getPlan` and `getPlanEvents` by name or by an access, `changePlanInputs`
and `splitStory` by name or by `access: write`; a pattern does not count, and a role without one of them does not load:

```yaml
  assistant:
    end: result
    workspace: none
    rights: [report, plan]
    tools:
      planner: {access: read, tools: [changePlanInputs, splitStory]}
```

The project's file has to list the planner as signed and release those operations in the same form, the two named beside
`access: read` too. The planner asks Porelo so at a plan's release and before each start of an assistant, as for a
deputy; an assistant whose tools are not released does not start, and the planner's log says which one is missing.

Its operations reach it through `porelo-mcp` 0.1.0~snapshot.47 or newer on the person's computer. An older one, such as
0.1.0~snapshot.43, cannot offer the planner's description as tools: the assistant starts all the same and answers in the
chat, but knows nothing of its plan.

Without such a role in the work rules no assistant starts. Each running plan has its own, as
[how it works](how-it-works.md#a-plans-assistant) says. Of several roles with `plan` the first by name is the
assistant's. The planner refuses its task every write that does not need the right `plan`, whatever the project
releases.

The optional key `assistant` of `stories/work.yml` says when it looks at the whole plan again, and names the agent it
runs with:

```yaml
assistant: {every: 60, afterTasks: 5, agent: claude, model: claude-opus-5-5}
```

- **`every`** is after how many minutes it does so: 1 to 1440, and 60 when absent.
- **`afterTasks`** is after how many ended tasks of the plan it does so too: 1 to 100, and 5 when absent.
- **`agent`** and **`model`** are the agent program and the model its start names, both or neither, as the deputy's.

It looks at the whole plan too once a run ended or an issue stopped. The three stand in the order it is started with,
and it keeps them itself. A wrong value or an unknown key is a fault of the load: the built-in times hold, and the
start names no agent.

## The words a pre-analysis starts with

The optional key `pre-analysis-words` of `stories/work.yml` holds the words the start of an assistant opens with when a
story without issues is dropped on **Accept**:

```yaml
pre-analysis-words: "Ask me what {story} leaves open, then propose its issues."
```

`{story}` stands for the story's id, wherever it is written. A text without it is taken as it stands, since the
assistant is told of its story anyway. Put the text in quotes: YAML does not take one that begins with `{story}` as a
text otherwise. The words are only the start's first proposal, and the person changes them as they like. Without the
key they are `Analyze the story {story} with me.`

Blank words, more than 4000 characters or anything but a text are a fault of the load, and those words hold too.

## What fails the load

A file that is missing, is no YAML or has no `work` mapping leaves no rule, with one fault. Otherwise a role or a
rule that cannot load is left out with its fault, and every other role and rule still loads. Such a fault starts
with `stories/work.yml:`, then `role <name>:` for a role or `<working state>:` for a rule; a role is told the first
of its faults.

- A rule: `role is missing`, `role '<name>' is not defined under roles`, or `role '<name>' did not load` beside
  that role's own fault.
- A rule whose state the workflow does not mark: `not marked working in stories/workflow.yml`.
- A role named `operator` in any case: `the name operator is taken by the person at the machine`.
- A role without one of its parts: `end is missing`, `workspace is missing`, `rights is missing`.
- A role's `tools` of another form: `tools is no mapping of server to its tools`, or `tools of <server>` with its fault:
  `is no mapping`, `names nothing`, an unknown key, an empty list or entry, an entry named twice, or
  `access '<word>' is neither read nor write`.
- An unknown word: `unknown key '<key>'`, `end '<word>' is none of push, findings, points and result`,
  `workspace '<word>' is none of own, foreign, readOnly, allRepositories and none`, `right '<word>' is none of push,
  reply, openThreads, resolveThreads, start, stop, done, report, reject, decide and plan`.
- Checked against the workflow, a rule: `the role '<name>' <end>, so the rule names blocked`,
  `the rule names blocked, and the role '<name>' <end>`, `blocked '<state>' is no work on what was found: its role
  '<name>' <end>` when the role at `blocked` pushes no work, `the role '<name>' <end>, so the rule names no then`,
  `then '<state>' reads no work: its role '<name>' <end>`, and `a rule with a result names no then and no blocked`.
- A rule a role breaks: `breaks <word> (<plain words>)`, naming every rule broken. The first five words are
  [Porelo's own rules](https://porelo-ai.github.io/core/rights/#the-rules-porelo-keeps-itself), which its Start
  would refuse; the planner adds the others.

| Word | The role holds |
|---|---|
| `foreignWorkLeadsOut` | another task's work with the project's services, push or tools |
| `foreignWorkNamesNoRights` | another task's work with no right at all |
| `rejectWithPush` | reject together with push |
| `rejectOverOwnWork` | reject without another task's work |
| `pushWithoutOwnWork` | push outside own work |
| `endNeedsPush` | an end that pushes work without push |
| `pushNeedsEnd` | push with an end that pushes no work |
| `pointsNeedAnothersWork` | an end that gives points without another task's work |
| `rejectNeedsPoints` | reject with an end that gives no points |
| `findingsNeedThreads` | findings at another task's work without openThreads |
| `endNeedsReport` | an end that reports findings or hands back a result without report |
| `foreignWorkNeedsReading` | another task's work with an end that neither reports findings nor gives points |
| `findingsNeedLandedWork` | findings in its answer without readLanded |
| `readLandedNeedsWorkspace` | readLanded at `readOnly`, `allRepositories` or `none`, which hold no landed work |
| `pointsNeedThreads` | points without openThreads and without reject |
| `decideWithPush` | decide together with push |
| `decideWithStart` | decide together with start |
| `decideNeedsResult` | decide with an end that hands back no result |
| `decideWithWorkspace` | decide with a workspace |
| `decideNeedsTools` | decide without the planner's getPlanWatch, getPlanWork, answerNeedsYou and reportTask under tools |
| `planWithPush` | plan together with push |
| `planWithStart` | plan together with start |
| `planWithStop` | plan together with stop |
| `planWithDecide` | plan together with decide |
| `planNeedsResult` | plan with an end that hands back no result |
| `planWithWorkspace` | plan with a workspace |
| `planNeedsTools` | plan without the planner's getPlan, getPlanEvents, changePlanInputs and splitStory under tools |

## Where a task works

Porelo refuses a task in the project's own repository whenever the project names other repositories, and allows it
when the project names none. The planner therefore holds an issue of the own repository back on such a project, with
the reason that no task works in the project's own repository, and orders it in no proposal.

- **`per: repository`** runs one task per repository the story's open issues lie in, the own repository left out where
  the project names others.
- **`per: story`** runs one task in the repository the rule names with its optional key `repository`, else in the one
  repository every open issue of the story lies in. With neither, the planner refuses the proposal and names both ways.
- **A project that names no other repository** works in its own repository, whichever `per` a rule names.
- **A `repository` that fails the load**: one the project does not name, or the own repository where the project names
  others, drops its rule with `<working state>: repository '<name>' ...`.

```yaml
work:
  Building:
    per: story
    repository: lib
```

## The analysis's agents

The key `analysis` of `stories/work.yml` names the agents of an analysis of stories and its bounds:

```yaml
analysis:
  hours: 2
  tokensPerIssue: 20000000
  lane: {role: analyst, agent: claude, model: claude-opus-5-5}
  reviewers:
    - {name: Architect, role: analyst, agent: codex, model: gpt-5}
```

- **`lane`** is the agent of each repository group; **`reviewers`** each read every repository. Each names a role of
  `roles:` whose workspace is `readOnly` or `allRepositories`, the agent program as a rule names it, and the model.
- **`hours`** is 1 to 168, **`tokensPerIssue`** above 0; one out of range is a fault of the load and the built-in
  value holds, 1 hour and 40,000,000 tokens.
- **Without a `lane`**, or with one that fails the load, the analysis takes the role, the first agent program and its
  model of the first rule with `result: ANALYSIS`, such as *In analysis*. Where no rule is one, the carried lane holds:
  the carried rules' first read-only role, with the program and model of the first carried rule that offers it. **A reviewer that fails the load** is left out. Any other wrong
  shape of the key is a fault, and the built-in analysis holds.
- **Without the key**, the built-in bounds hold, with no reviewer.

## Read only from the default branch

The planner reads `stories/work.yml` only from the default branch of the planning repository, even when the project
names another branch. A role changed on any other branch, a task's branch among them, changes nothing a task may do
until a person lets the change onto the default branch. That is why the file needs no signature. While the default
branch cannot be read, the planner names that as a fault of the work rules and starts no work; the board stays.

## Four eyes

A task of a role that reports findings, gives points or holds a judgment is always another task than the one that
built the work it reads; the planner refuses its start under that task's name.

## Manual issues and the person at the machine

For an issue whose worker is `MANUAL`, the planner starts no task and offers no role. A person moves the issue, and
the stage record names the move as a person's. The person at the machine is held to no role.
