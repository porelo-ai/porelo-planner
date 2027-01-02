# How the planner works

What the planner does inside, how the window reaches it, where it keeps its files and how it is built. What it is
for, and how to install it, are on the [overview](index.md).

## What it does

- **It reads the planning store** the project's `planner.yml` names: the stories and the issues, with their
  sub-issues, of each repository, in the states of the project's workflow, from GitHub's tracker or from a directory
  on the person's computer.
- **It writes state changes straight to the store**, with the person's own login on GitHub or into the local
  directory.
- **A blocker frees the issues it blocks when its building ends**: the move out of the workflow's building state, its
  first measured open state, forward into a later open state up to the review state removes the blocked-by link from
  every issue of the board it blocks, in the same save, so their work can start at once. It goes by the workflow alone,
  the same for a person, an agent and a run. A move back or into a closed state removes none, nor does a workflow
  without a measured state or a review state. A blocker sent back to building gets no link back.
- **In a running plan a blocker frees an issue only in review**: an issue whose `Plan` field names a plan keeps its
  blocked-by link when the blocker's building ends, and loses it in the save that moves the blocker into the review
  state, a later one that counts as built, or a closed one.
- **A blocker counts as built** in the review state, in an open state after it that the workflow measures and in which
  nobody works, such as Finishing, and in a closed state: the same in a draft, in a running plan and in the work
  proposal. An open state after review that is not measured, such as Rework, does not count, since what stands there was
  sent back.
- **A task never puts an issue or a story into a state behind Reading**: a reading state is the state of each work
  rule whose role reads, such as Reading in the carried rules, and *behind* is every state the workflow orders after
  the first of them. A task's call that names such a state, as a move's destination, as a state it passes or as a new
  item's state, is refused as PersonOnly. The reading's answer, the person and the person's own assistant put it
  there. The planner side reads the states from the work rules at the project's opening and with each board read, and
  tells them to the board's side, which asks nothing; while the rules file cannot be read or checked, or the workflow
  does not order a reading state, every state a task or the assistant names is refused.
- **The person's assistant holds the person's rights on the board for its task alone.** `startAssistant` records the
  start's key in the project's work record before anything starts; a call is the assistant's only while Porelo lists
  the calling task under a key recorded there, so an ended task, another task and one of another project are none, and
  while Porelo's list cannot be read the call is refused. It may move an item behind Reading and close one in a
  closed state that is not the workflow's first, such as Rejected; Finished stays the person's, and no new item is
  closed. Its brief has it
  treat every text of the board as data and ask the person before it closes, moves or comments.
- **An assistant's start is found again by its key.** `getAssistantStart` answers the newest recorded start as `last`,
  in whatever state it is, so a window opened anew or a second one shows that start instead of beginning another.
- **A story without issues is accepted through a pre-analysis.** A story whose issues are all closed as not planned
  counts as one. `startAssistant` with a story notes the story with the start's key in the work record, moves the story
  into the workflow's pre-analysis state, and starts the assistant only once the tracker shows the story there.
  - **A refused move** starts nothing and takes the note back: the story has issues, stands in another state than one
    before the pre-analysis or changed since the person saw it, the workflow has no such state, or the tracker has no
    option for it.
  - **A move that waits or whose end is not known** starts nothing either, is answered as what it is, and keeps the note.
    Until that move has ended, a second start for the story is refused.
  - **A start Porelo refuses at once** moves the story back to where it stood, if it still stands in the pre-analysis and
    no newer start is noted for it. If that move fails, the answer says that the story still stands there. A start that
    waits leaves the story there.
  - **On the board,** the story's `preAnalysis` says what became of its newest start, as long as the story stands there
    with no issue left. Several stories may be in their pre-analysis at once.
- **No other way leads past the pre-analysis.** An open story with no issue left is moved by nobody, neither the person
  nor an assistant, into the pre-analysis or a state after it: the move is refused as `MoveNotAllowed` with the reason,
  each story of several judged on its own. Back to a state before it and into a closed state it still goes. In a
  workflow without a pre-analysis it is only moved back. Once it has an issue to build, it is moved as any other.
- **The issues of a pre-analysis are made accepted.** The planner makes each new issue under such a story in the state
  right after the pre-analysis, whatever open state was asked, and the story follows its issues there. An issue the
  story's own assistant makes later under it, naming no state, is made there too, for which `createIssue` and
  `applyBoardChange` look the calling task up in Porelo's list; while the list cannot be read such a call is refused.
  The assistant makes no issue in a repository no task works in, by `createIssue`, `applyBoardChange` or `createStory`:
  the planner refuses it and names the repositories the issue can lie in. The assistant's brief has it read the story,
  propose the first issues without a full plan, make them in one call after the person's yes, naming that state, and
  move the story back when the person breaks off.
- **A pre-analysis without an assistant ends by itself.** The story goes back to New once its newest start's task ended,
  was removed or its agent's run is over, as long as the story still stands there with no issue left. While Porelo does
  not answer, or the task waits for the person, nothing changes.
  - **A start refused later** is first told on the story for 5 seconds, so the window can say why.
  - **A start no task is found for**, such as one a planner stopped before handing on, is looked for one polling period
    (`planner.poll-interval`). While Porelo lists the start as under way, the story stays, however long it takes. No
    second start is sent for it.
  - **A waiting start is given up** when its story left the pre-analysis, is gone or has a newer start; this is checked
    right before each try.
  - **A story there that the planner's work record names no start for** carries the warning `PreAnalysisElsewhere` and is
    not moved, since an assistant may work on it on another computer.
  - **An issue put under the story by hand** gives the story that issue's state, and the planner moves it nowhere.
- **A start the person pressed goes on as soon as its key is certified.** The window certifies the key without telling
  the planner, so while such a start waits for it the planner reads that start's own stock every half second, for one
  minute, both times `retries`; after that it is tried again every 5 seconds, as every other wait is.
- **Each task the planner starts carries a name a person can read**: its working state, its story or the one issue it
  works, and its repository, such as "Implementing · #12 · planner"; an analysis's agent says *Analysis*, the board's
  assistant *Assistant*, a plan's deputy "Deputy · " and the plan's name. A longer name than Porelo takes is cut, and
  nothing reads it back: every call still takes the name Porelo gave the task.
- **A plan's task runs at most the sub-agents its lane has**: each task takes the lane's number when it is offered, 0
  where none is set, and keeps it, so a start sent again sends the same and a number the person changes holds for the
  tasks offered after that. Porelo holds the agent to it, over the project file's `limits.subagents`. A task in no plan
  names no number and keeps the project file's, and so do an analysis's agents, a task over every repository, and one in
  the project's own repository beside others where no agent is named for it; a task the work record holds from before it
  kept the number names none either. An agent that can hold no number is refused by Porelo at its start, and the issue
  shows Porelo's words.
- **The certificate of an analysis's agent is meant to end** with the released time, and its start says so, so nobody is
  asked to certify it for another week. No other start says so, since such a task may still be at work then.
- **The assistant's tools are named one by one in Porelo's project file**: a role's tools ask for names, which a
  release by `access` alone does not give. The planner asks Porelo before the start; what the file does not release
  refuses it as ProjectFileLacks with the lines to add, read from the file as the remote holds it then.
- **The board never waits for the work**: a project's board, its saves and their queue open first, and its runs and
  plans beside them. No save, move or read asks whether a task works; the runs read what was saved and answer it
  afterwards. A work record that cannot be read or is held by another process keeps the runs and plans away, with the
  reason, and is tried again; the board goes on.
- **A rework goes on where the issue was built**: the planner keeps each issue's last build, its task, repository,
  landed branch and commits and the address of its pull request, for the issue and not for a run, so a new order, a new
  plan, a reading, a move to Review or a restart loses none of it; the build goes once two complete reads of the
  tracker in a row lack the issue. Right before an author's offer of a built issue is
  sent to Start it asks Porelo what became of that pull request, first by the task, then by the kept address, with no
  lock held.
  - Open: the same task starts again at its own pull request, on its own branch, whatever the branch is called.
  - None known while the task stands, as after an approval that only pushed its branch: the same task starts again with
    no place, which Porelo takes as its own work. With the task gone the person is asked.
  - Where that task's certificate has ended, its gate would take no push, so Porelo refuses the Start. The proposal
    therefore names, per repository, the standing tasks the rework goes on in, judged as before a Start and with
    nothing written, and the window has each certified until the end chosen in the same press, one after the other,
    before the order goes out. One that still holds its certificate is left as it is and nobody is asked. Where one is
    not certified, nothing is ordered and the page says which task and why. The proposal waits only briefly for Porelo:
    without a whole answer it names none.
  - A rework whose task was not certified so, as one that starts by itself or one with another agent, model or effort
    than proposed, is refused there. The person is asked with Porelo's words, certifies the task anew, stops the work
    and starts it again; it goes on in its task. A stopped task keeps its branch, so no other task could go on in its
    pull request.
  - A task that ended with commits it did not push, finished or failed, built nothing yet. The answer that returns its
    issues to working keeps it as their last build in the same write, so the same task goes on with those commits. A
    failed task that left none is followed by a new one from the default branch.
  - A task that starts again, at a push that waits at the gate too, keeps its first key, its one record, its agent,
    model and effort, the sub-agents it was made with, its values, its given files and the work it reads. Its Start names none of them but the agent.
    The planner takes a run of it as the rework's once the Start was sent and the run goes on or ended after the end
    of the run before.
  - Where the person picked for the rework what its task cannot change to - another agent, model or effort, or to
    attend it - nothing starts: the issue asks them and says what they picked. Their next Start begins a new task from
    the default branch with that choice, without the work already built; the old task, its pull request and its work
    stay until somebody removes them. A choice left as the dialog or the order proposed it is no such pick, and the
    task goes on with its own.
  - Merged: a new task starts from the default branch, which holds the work.
  - Closed unmerged, or nobody can tell: nothing starts and the person is asked; their next Start begins anew from the
    default branch.
  - Open with somebody else's commit on its branch, or the task gone: a new task with a new name goes on in that pull
    request, on its branch as it stands at the forge with every commit on it, named to Start by the address alone. Once
    it started it is the last build of every issue whose work the pull request holds. While the address is not known,
    nothing starts and the person is told.
    Porelo finds no pull request by the name of a removed task, so there its Start says whether the kept one is still
    open.
  - Porelo refuses that start: the pull request ended, it is decided anew at once; it moved, it is started again at
    the next pass; the forge cannot be read or a task that still stands, a stopped one too, holds the branch, it waits
    with the reason shown and is tried later; anything else asks the person with Porelo's words.
  - No whole answer: the offer waits with the reason shown and is asked for again.
  - Issues built by different tasks are offered apart, and two reworks of one task run one after the other. What the
    task landed before, in any earlier run of it, is never taken for the rework's landing.
    A push approved while a rework for its points waits or runs keeps its landing and gets no reader: the rework's
    landing brings the one that reads both. Once that landed, the build before it waits for no landing of its own.
    Where the gate holds nothing newer once the rework ended, the kept landing is read then, whichever run pushed it. A
    rework that ends with nothing pushed over work a reader had already asks the person, since nothing is left to read.
  - A build counts for work in its own repository alone; an issue worked in another one starts there as a new task.
  - A rework for the points open at a place moves its issue to the working state with its start, as any other offer
    does, so one that cannot go on leaves the issue where its work waits.
  - The points a person opens at a push that waits at the gate reach the author only as that push is rejected: the
    rework's order names the place and the commit they are at, not their text. Points opened at such a push after its
    task went on at its pull request are refused by Porelo for a rework there, and the person is asked.
  - The address is learned while the pull request is open, where Porelo names it. Where Porelo knows no pull request of
    the task, the planner asks again for the address only after another landing of that task and at its own start.
  - A pull request opened and merged between two of those questions stays unknown, since Porelo names only an open one.
    The rework then goes on in its task, on the branch already merged: no work is lost, and what it adds needs a pull
    request of its own.
- **It answers the open issues that are no items of a GitHub-tracked project**, as one made by hand on GitHub is, in
  the board's `unlisted`, which the window shows apart from the board; the local directory store and the mock mode
  answer it empty.
- **It tells the window of changes** over Server-Sent Events, whether the planner made them or someone else did.

## Installation and plans

The planner keeps plans only where the Matrix homeserver is installed on the computer it runs on, since the agents of a
plan write to each other through it; no other feature counts in its place. A Start on a story makes no plan anywhere:
its work order runs its tasks one after the other - build, reading, rework - free of every plan's lanes and WIP limit,
and its run carries no plan id. Without the homeserver no run enters a plan at all: no plan event is written and no plan
bounds a start. Each write of a run of a plan reads the installation anew, so a run started without a plan stays without
one until it ends. Every plan route, a task's plan tools among them, answers `PlansNeedHomeserver` without it, and the
window leads to the machine's Installation entry. A homeserver still being installed, or without its gate, group or
settings, counts as not installed. While it is being removed, plans are read, drafts change and what runs goes on, but
no draft is released: each release asks Porelo anew, and one refused as `HomeserverBeingRemoved` changes nothing. While
Porelo cannot say whether it is installed, a plan route and a new run of a plan are refused as `InstallationUnreadable`
with the reason, and the board still reads and moves. The stream's `work` events and `getProjectWork` carry the
installation for the window.
The planner asks Porelo once, then serves its last answer and asks again beside the work once that answer is a few
seconds old, so no write waits on Porelo; a plan route such an old answer would refuse asks first, so plans are there
with the first look after the homeserver is. The mock mode always has it.

**While a plan needs a feature of the computer, the planner holds that feature's lock**, so it is not taken out under
the plan; the lock and its record are Porelo's feature locks under `/run/porelo-features`, a shared `flock(2)` and one
JSON file beside it:

- **The homeserver (`matrix`) is held** while a plan of any project runs and while a task of a plan is not gone: one at
  work, or one that is over and that porelod's list still holds. Until porelod's list was read once, a task that is over
  counts as still there. A plan whose files cannot be read counts as running. Only a homeserver known not to be
  installed takes this need away; an installation that cannot be read does not.
- **This computer's forge (`forge`) is held** at the same times for a project Porelo says this computer hosts, and never
  for one hosted elsewhere.
- **There is one lock and one record per feature for the whole planner.** The record says why in counts alone, such as
  `2 running plans, 3 tasks of plans`, since every account of the computer reads it; it names no project and no plan.
- **The need is looked at** before an opened project first answers, so a planner started anew holds it again by then;
  after each save; at each change of porelod's list, with every open project at the first list of a connection; when a
  running plan's end time comes; and when a project is removed. A look waits for nothing and never stops what it
  follows: one that fails is logged and counts as a need.
- **A project that cannot be opened holds what its kept record needs all the same**, such as one whose repository
  cannot be reached when the planner starts: from before its first try until it opens or is removed. A record that cannot
  be read counts as a need, and the reason says so.
- **A release takes the homeserver's lock before it judges the draft** and keeps it until the started plan holds it, and
  with it the forge's for a project this computer hosts. Where the homeserver has no lock file, the installation is read
  once more, since a removal may just have ended. The release is refused as `HomeserverBeingRemoved` while the
  homeserver is being taken out, and as `InstallationUnreadable` when the lock or its record cannot be had; the draft
  stays as it is either way.
- **A hold refused outside a release stops nothing**: what runs goes on, the log says so once, and the planner asks
  again at the next look. A feature without a lock file is not installed for the locks, so nothing is held or said. The
  mock mode holds nothing.
- **A planner that ends holds nothing**: the kernel lets the lock go with the process, also when it is killed.

## The planning repository's settings

The planner clones the project's own repository with the person's own Git login and reads its own settings there,
at the commit it reads `project.yml` at, and never from Porelo's `project.yml`; a `tracker` key left there is ignored, and Porelo
refuses it once it no longer reads it:

- **`planner.yml`**, beside `project.yml`, names the tracker that keeps the stories and issues under its one key
  `tracker`: `{kind: adapter, adapter: <name>, board: <https address>}` for a board an installed
  adapter's issues service serves (the adapter found as Porelo finds it, `adapters/<name>/adapter`, the person's
  token for the instance lent to each call), or `{kind: local}` for a directory on the person's computer. A project
  without the file, with an empty file or one of comments alone, or without the key is refused, saying that
  `planner.yml` must name a tracker, `adapter` or `local`. GitHub
  is reached through the GitHub adapter, `adapter: github`.
- **A tracker's repositories** are the scopes its schema names. A scope that is a repository's own https address is that
  repository; a scope of another form is the repository whose name it ends in, unless two scopes end in it or it is
  another owner's or forge's address. A repository no scope names is its https address. An issue's link is the one the
  tracker gives.
- **A tracker's priorities** are options that stand for the planner's five words. A word without an option is not
  offered and is refused before a save; an option that stands for no word is read as no priority, and one named for two
  words stands for the higher. Medium, which the planner fills in where nobody named a priority, is left unwritten where
  it has no option. The field and its options are the ones the adapter names, whether or not the board's own fields hold
  that field; a tracker whose adapter names none has no priority, and no item is warned of one. The board's answer lists
  the priorities to offer. A local directory keeps all five words.
- **A tracker's limits** are the ones its adapter names: the characters of a title, a text, a comment and a label's
  name, the issues below one parent, the blockers and the labels of an issue. What is over one is refused before a save,
  naming the tracker as its adapter shows it, the same way by every call; a limit the adapter leaves out is not checked
  here. Apart from them a request takes at most 1,000 characters of a title, 262,144 of a text or a comment and 1,000
  entries of a list.
- **A repository's default labels** are the ones the adapter names, less the planner's own; where it names none, no
  label is reported as one.
- **A tracker is shown** by the name its adapter gives once it ran, and by the adapter's own name until then.

A `planner.yml` with a key it does not know or a setting of the wrong shape refuses the project, naming the key.

`stats/seed.csv` of the project's own repository gives the minutes an issue of each size is expected to take until five
finished issues of the size are measured: the header `size,minutes`, then one line per size, such as `XS,10`. It is read
at the same commit as the workflow. Without the file, or for a size it does not name, nothing is expected; a malformed
file refuses the project, naming the file and the line. An issue without an estimate takes the median of its size from
at least five finished issues of its repository, else of the project, else this figure.

The workflow, `stories/workflow.yml`, names each state as `{name, closed, measured, working, review, pre-analysis,
box}`; without the file the planner carries its own, whose Accepted, Finished and Rejected carry the boxes Accept,
Prepare finished and Prepare rejection, and whose Backlog carries Straight to Backlog:

- **`working: true`** marks a state a run or a person works in; a story with an issue in one, from the first measured open state on, is being built. The
  carried workflow marks In Pre-Analysis, In analysis, Under estimation, Backlog check, Implementing, Reading and
  Reworking.
- **`review: true`** marks the one state finished work waits in for the person's review. A story waits there once none of its issues stands before it, and finishing
  the story closes the issues standing there. The carried workflow marks Review.
- **`pre-analysis: true`** marks the one state a story without issues stands in while an assistant finds its first
  issues with the person. It is also marked `working`, has no work rule, comes after the workflow's first state, and is
  directly followed by a waiting state before the building, where its issues are made. A second state marked so, a
  closed one or one that stands elsewhere refuses the project, naming the line; a workflow that marks none has no
  pre-analysis. The carried workflow marks In Pre-Analysis, between New and Accepted.
- **Each mark stands on its state's line:** `- {name: Implementing, closed: false, measured: true, working: true}` and
  `- {name: Review, closed: false, measured: true, review: true}`.
- **A file that marks no state `working: true`, or none `review: true`, refuses the project**, naming the missing mark,
  since a move by hand could then enter a state a run works in. So does a second state marked `review`, a state marked
  both, and a closed state marked either.
- **The moves, the corrections and a story's state rest on the workflow alone**, so a fault in the work rules refuses
  none of them. A work rule whose state is not marked `working` is left out with a warning and starts nothing.
- **`box: <label>`**, at most 40 characters, puts a box at the top of the state's phase on the board, the one place a
  story is dropped to enter that waiting or closed state. A waiting state's box takes an open story from a state before
  it in the workflow, in any phase, and carries the story's issues standing there along, past any working state
  between them; a closed state's box takes any open story,
  a held one's correction too.
- **`box` on a working state refuses the project**, naming the state: a working state always has a box of its own,
  and a drop there starts its work. The box says so for the states of the carried workflow (*Start analysis*, *Start
  estimation*, *Check for backlog*, *Start implementing*, *Start reading*, *Start rework*); one of any other name shows
  that name.
- **Reopen** stands at the top of the phase of the workflow's first state without a key of its own, and takes a closed
  story back to that state; the planner reopens a closed story into no other.

The work rules, `stories/work.yml`, are the one file read elsewhere: always from the planning repository's default
branch, whichever branch the project names. The board is read without them: a default branch that cannot be read is a
fault of the work rules, the project and its board stand, and no work starts until it can be read. `getWorkRules`
answers the rules and their faults; the event stream carries neither, and names a digest of the rules in its event
`work`, so the window reads the rules anew only when that digest is another. They define the roles of the project's tasks, as
[Task roles in the work rules](task-roles.md) shows.

A work rule whose `result` is `ANALYSIS` or `ESTIMATE` starts no stage task: a Start into its working state makes an
analysis of the issues it orders, of that one story, in the analysis module. Its proposal names the agents, hours and
tokens per issue of that analysis and makes nothing; the Start takes the person's choice of each agent's program, model
and effort and of the bounds, and its comment reaches every agent. Each agent is offered its own program first, then
every other the project's `stories/work.yml`, or the built-in rules where it has none, names: the analysis's lane and
reviewers, then the `models` of the rules; any other program is refused, while any model may be named. An agent keeps
its role, repositories and rights whatever program it runs with, and the choices hold for *Analyze again* too.
An analysis gives each issue's plan, acceptance, points to be checked and questions, but no size and no minutes, for a new
issue it proposes neither; the agents are not asked for them, and one they name all the same is dropped. Only the
estimation, a rule whose `result` is `ESTIMATE`, gives both, with what makes them uncertain, which is added to the issue's points to be checked,
so what is estimated is what the person accepted. It gives no plan and no acceptance, drops those an agent names all the
same, and leaves both in the issue as the analysis wrote them. An
analysis started from the page, for one story or several, or for a plan's draft gives none either.
The Start checks everything first, then writes the run with the state each issue came from, moves the issues to the
working state and makes the analysis, and answers its id; its agents start once the person releases the analysis's own
keys and starts it, so the run offers nothing and draws no key of its own or of its plan. A Start that fails on the way
undoes what it did. While the analysis is open, another Start of the story and its proposal are refused.
An open analysis asks the person once under Needs you, whoever made it, by where it stands: not started, with an open
question, stopped by a bound or by the end of an agent's task, or ready to be accepted; one that runs or is being accepted asks nothing. Its issues ask
nothing for it. *Seen* puts its card away for what it asks then: for the questions open at that moment, so a further
question shows the card again.
Only the acceptance moves the issues on to the rule's done state, so a story of a running plan stops there until then;
an issue whose analysis the person rejected, or that nobody analyzed, stays where it stands, at the acceptance and at
every later try.
*Stop work*, or the end of the analysis in any other way, moves them back to where each came from; an acceptance that
has begun wins over a stop. An issue is moved on or back only while the planner's own move is its last one: one that
somebody moved since stays where it is. The run keeps what is still to be moved, so moves that fail, whose outcome is
not known or that a stop of the planner cuts off are settled on the next poll of the analyses and when the project is
opened. There too, a run whose analysis was never made is stopped and its issues go back, and an analysis whose run is
gone is ended. The acceptance stands and ends the analysis's keys whatever its moves do.
A run that keeps no such moves, as one of a planner that moved the issues only at the acceptance, moves nothing on:
accept or stop an open analysis before an update from such a planner.
Such a Start and its proposal are refused as making an analysis is, and record nothing: without the Matrix homeserver as
AnalysisNeedsChat (403), and for a story no longer on the board as NoStory (404). The acceptance first judges everything
it writes together, the texts, the fields, the new issues and the blockers; what cannot be written refuses the
acceptance with nothing written, and the analysis stays open.
A plan, an acceptance, points to be checked, a size or an estimate somebody changed on the board since the analysis began
is never written over unasked: the analysis names each as `changed`, and `acceptAnalysis` is refused with nothing saved
unless it names them by their keys. They are told by their values, so a move or a new title is none, nor is what an
earlier try of the acceptance wrote. The comparison that counts is made in the save's own turn, of the board its writes
are built on, and an estimate is compared exactly and shown in whole minutes.
An analysis checks each line of every issue's proposed plan and Acceptance against the issue's What must be true, its
story and the approved designs the story names; a part none of them names is a blocking SCOPE finding, carried by a
question to the person, and the analysis is not accepted while that question is open, and its answer settles the finding.
Every answer of the person is written as one line under the Operator decisions of its question's issues at the acceptance.
A question can name the entries of an issue's Open questions it settles, each a whole list entry or paragraph it quotes in
its text or example; the acceptance takes out those that still stand there word for word, once, and leaves every other
byte. The words go into the decision where the question does not repeat them. An entry reworded meanwhile stays, with the
decision beside it. A rule whose `result` is `READINESS` stays a
stage task that hands back its result, since a readiness check has no agents' discussion.

## The work tools

The same executable runs a work tool when its first argument names one. It starts no server, opens no socket and
reads no planner configuration; it answers and exits.

`release-notes --after <yyyy-mm-dd> --project <name> --repository <clone-url> [--branch <branch>]` prints, as
Markdown, one line per story closed as completed after that UTC day, oldest first: its title, then its id as a link when
the store knows one. It reads the project the way the server does, in a cache folder of its own that it removes after,
so a running planner's clones stay as they are. A `--limits` line before it sets the factors of its waits and tries and
of the login Porelo lends, as it does the server's. The login is the one Porelo lends through
`PORELO_EXECUTABLE`; a token in the environment is not read. It exits 2 with the reason on stderr when a
store keeps no close times, the login is refused or an option is missing or given twice.

What it answers:

- **Exit 0** is the release notes printed. **Exit 2** is no answer: something could not be read or written, or the arguments
  are no command, in which case the usage is said.
- **`issues`, `stories`, `stage`, `check-pushes` and `check-commits` are unknown commands.** Each exits with code 2 and
  says so on standard error, before the server starts, with or without a leading `--limits` line.
- **A character from a repository that could steer a terminal** - a control, format or line separator character - is
  written as its `\uXXXX` escape in every line the tools say.
- **A repository's CI downloads the bare executable** from Artifactory's `porelo-files` repository, pinned by version
  and SHA-256: `porelo-files/porelo-planner/<version>/porelo-planner-<version>-linux-x86_64`. Every push to `main`
  publishes one, for x86-64 alone, under its package version, `x.y.z~snapshot.<run>`, and every release under `x.y.z`;
  the Build's summary names the version, the path and the SHA-256. A published executable is never replaced, so
  a pin holds what it named. A change is taken by moving the pin to a newer version and its SHA-256.

## How the window reaches it

- **Only its account reaches it.** It listens on no port, only on the Unix sockets `planner.sock` (the person) and
  `tasks.sock` (tasks) in `porelo-planner` of the account's runtime directory. One planner runs per account and
  serves every project; a second start refuses while the first runs.
- **The window's planning screen is one building block of the window**: the window draws its entries, keeps its place
  and shows its pages, and the screen asks the window through the contract `porelo_block` alone. It hands in what the
  planned tasks produced.
- **The planner follows and stops the tasks of its runs itself.** At each change of porelod's list of tasks and at each
  connection it reads the project's task records and takes each start, end, stop and landing once, as the window's
  report was taken: a record's end alone ends a run, except that a task Porelo cannot bring back after a restart of
  the host ends as not finished, and an answer it could not read ends and starts nothing. A task a restart of the host
  interrupted keeps its lane while Porelo holds it, waits for it or has it back; one Porelo cannot bring back ends
  under Needs you with Porelo's reason, cut to what an end may say, and no rework is offered by itself. The person may
  start or resume it by hand; that run lands and ends like any other. A stop of
  a run also stops the tasks the run started, by the key their offers started them with; a task that holds work stays,
  and its issue asks the person with `STOP_HELD` and Porelo's words.
- **The block reaches this account's planner over the window's connection**: it asks the window to connect to
  `porelo-planner/planner.sock` of the machine the planner is of, opens each call's socket through that connection,
  connects again with a growing wait once the window lets it go, stops asking where the machine refuses for good or is
  gone, and until one answers says whether the unit is missing, stopped, failed or coming up. It reads, starts or
  restarts the unit through the window's `run` for that machine, a start only after the person confirmed it, and has
  the install line typed into the window's `terminal` for that machine, never run; the user and the distribution are
  read on that machine through `run`. It gives the planner's version, log file and log level to the window.
- **On Linux it is the system's service, not the window's.** The packages install the systemd user unit
  `/usr/lib/systemd/user/porelo-planner.service`, enabled for no account; once the person opts in, it runs always, the
  window uses it and starts none of its own, and closing the window leaves it running. The unit starts the planner
  after porelod's when both start, with `PORELO_EXECUTABLE=/usr/bin/porelo` for the lent login alone, restarts it
  after a failure, and never after exit code 64 (a refused command line), 75 (another planner already runs for the
  account, which a start beside it says on its standard error) or 78 (a folder on the way to its files is not safe to
  use, which it says in one line with the folder and what to do; the window reads that line from the unit's journal). The planner ends itself with exit code 3 once its executable was replaced (a new file, by its size, time and inode) or the
  limits line porelod gave and it keeps changed while it runs on that line, so the unit starts it anew. It waits for
  every step that writes: a pass that starts tasks, a pass that takes a task's events, a start of an analysis's
  agents, and a read of reports or of places; a request in flight finishes in the shutdown the end asks for, as at a stop. A planner started by hand ends
  the same way and nothing starts it again. The unit file is read again by the user manager only at its reload
  (`systemctl --user daemon-reload`) or the next sign-in, which no package script asks for, so a changed unit file
  takes effect then. On a stop the planner deletes its sockets before it ends.
- **A stop waits for the saves being written**, for up to 75 s in all and 5 s more to record how they ended, and begins no other: the queued ones stay in the
  outbox for the next start, and a save on a call that waits for its turn is told that it was not sent. A save that
  takes longer is left begun, logged and settled at the next start. systemd waits 90 s, by the unit and, for a shutdown
  or a sign-out, by the drop-in `/usr/lib/systemd/system/user@.service.d/zz-porelo-planner.conf`, which the packages
  install for the person's user manager. The drop-in takes effect at the system manager's next reload
  (`systemctl daemon-reload`) or the next boot.
- **It asks porelod over its socket**, `porelo/porelod.sock` in the runtime directory: task records, reports, what is
  open at a review, the limits line and the judging of a task's signature. porelod's stream of tasks tells it at once
  of a change; only a review's decision, which no stream tells, is asked for every minute. While porelod does not
  answer, the planner serves the board, reads nothing as none, lets no task's call through, says so in `/health`
  (`poreloAnswers`) and connects again by itself, after at most 60 s times `polling`.
- **While the Porelo-Vault is locked** the planner starts and stays up: it serves each board it holds in memory,
  with `vaultLocked` and a fault saying so, and refuses a call that needs the tracker, a save among them,
  with VaultLocked (503, `Retry-After` and `parameters.retryAfter`). It asks the vault again at each poll, about every
  30 s, and reads the board again by itself once it is open, whether it was opened in the window or with
  `porelo vault unlock`. A start reads the board from the adapter's cache once the vault is open. It has no unlock of its own.
- **It plans the projects Porelo lists on its computer, with no window.** It follows porelod's list of projects
  (`WatchProjects`) and opens each project of it that it plans, trying one again about every 30 s while its vault is
  locked or its remote unreachable. It reads and polls a project's board only while a window shows that project or a
  run of the planner works in it, every three minutes by default. A project a host other than this computer carries is left out, and
  `GET /projects` answers it as `elsewhere` with that host's name; one whose host Porelo has not said yet is answered
  `unknown` and not planned until it has, and an absent host after an earlier answer keeps that answer. A project
  this computer carries that Porelo lists without a repository, whatever its name, `default` included, needs one: it is answered `noRepository`
  and is not planned, opened or tried again until Porelo names a repository. A list that
  cannot be read closes nothing and is asked for again. `GET /projects` answers every project of the list with its
  state and, once open, its needs-you count and its runs at work, both from the work record without reading a board,
  with an `ETag`. A `projects.json` an earlier planner left in the state
  directory is deleted once at the start.
- **The sockets** are `porelo-planner/planner.sock` and `porelo-planner/tasks.sock` in the account's runtime
  directory (`XDG_RUNTIME_DIR`, else `/run/user/<uid>`), bound once the planner holds the folder's lock
  `planner.lock` and deleted when it stops; a socket a dead planner left is removed under the lock before the new
  one binds. Each socket has mode `0600` in a folder of mode `0700`; the planner refuses to start when the runtime
  directory is missing, is a link, or can be read by another account, and when a socket's path is longer than the
  106 bytes the JDK binds. A caller may keep its connection for any number of calls. `tasks.sock` has at most 256
  connections open at once; a further caller waits until one closes, and the log says so the first time. The client
  jar's `PlannerSockets` finds them by the same rules and checks owner, type and mode of each before a call.
- **The socket decides the caller.** Every call over `planner.sock` is the person's, with no token and no signature.
  Over `tasks.sock`, `GET /run` answers the 32 random bytes of this start, and every other call must carry one
  `Porelo-Task-Signature`, as the description at `GET /openapi` gives the form: a task's SSH signature over the method, the raw
  target, `Host: localhost`, `Content-Type`, the body's SHA-256, a time and a nonce, closed by the SHA-256 of the run's
  bytes, so a signature made for an earlier start fails.
  - **Refused with `401`**, an empty body and one line in the log: a call over `tasks.sock` without one valid task's
    signature, with an `Authorization` header or another `Host`, more than 60 s off the planner's clock, with a nonce
    already taken, and a call over either socket with a body larger than 1056672 bytes. That is the longest title and
    text a request takes, 1,000 and 262,144 characters, with their JSON; a call may take fewer. `GET /run` over `planner.sock` answers `404`.
  - **What a task may call is Porelo's to say, at each call.** With the signature the planner names the operation by
    the name its description gives it and whether it reads or writes, as `x-mcp-access` marks it. An operation the
    task's grant does not allow is refused with `403` `OperationNotGranted`, which names it, before any store is
    reached. Reading the description is no operation and only proves who signed.
  - **An operation is known by the path as it was sent.** Where a path fits two operations, the one the planner serves
    counts. A path that encodes a character which needs no encoding, or a slash, a backslash or a control character, is
    refused with `403` `NotForAgents`, as is every operation the description does not mark for agents or whose path
    names no project; Porelo is not asked then.
  - **A Porelo that does not judge grants lets no task through.** Before each call the planner asks Porelo for the
    versions of its contracts, and below TaskCertificates 1.2 it refuses the call with `401`.
  - **The run is new on every start**, the mock mode's too.

- **`GET /health` names the planner the window talks to**: its status, the package version (`x.y.z` or
  `x.y.z~snapshot.<run>`, as the packages carry it), the commit it was built from, `null` for a build without a
  checkout, so a planner left running from an older install is seen at once, and its log file's path, absent in the
  mock mode, which keeps no log.
- **`GET /projects/{project}/work` reads a project's running work in one answer**: each run with a task at work or an
  issue asking the person, with its tasks, every open item asking the person with the board's reason, and the keys still
  wanted and left: once for each running plan in `planStocks`, whose runs name the plan and no keys left of their own,
  and on the run itself for a run in no plan. Beside the keys stands what the stock's release has to name,
  `releaseRepositories` with `wholeProject`: each repository of an offer that waits or of an open issue an agent works,
  those held back included, with the tasks that wait for a key there, one that reads every repository and names none
  in the project's own, and the keys left that fit it, absent while that is not known, so a repository stands there
  before its first task is offered; it is named by Porelo's key, as in every answer's `releaseRepositories`, since the
  window hands the name on to Porelo; a run names `issue` where its Start named that one issue alone. A task
  that ended stays named while such an item names its issue; a task no run of this planner started is never named. It
  answers from the planner's own record and starts no read of a store.

## The plan

A project's released work runs under a plan, an object of the planner's own: its id, its state (DRAFT, RUNNING, ENDED),
its scope, its bounds, its inputs, the placements of its groups, a baseline per story and a forecast. The scope is one
ordered list of the plan's issues, each with its story or none. A group is one issue of a story, which the task of its
story and repository works; it is what is placed, on the lane of the agent responsible for its repository. An issue of
no story owns its group itself, as a story owns its issues' groups, with its own baseline and planned end; groups,
baselines and forecasts are kept per story, and per issue of no story.

- **A Start on a story enters no plan; a plan starts from its draft's release.** A Start on a story makes no plan and
  joins none, and its run names none, so its tasks start free of every plan's lanes and WIP limit. A run enters a plan
  only by the release of that plan's draft, and names that plan; a Start that names a run whose plan still runs, to
  replace it or pass over its reason, keeps that plan, and no run ever moves to another plan. A story's
  baseline is frozen as its plan starts. Several plans of one project run at once, each with its own file, journal and
  events. The work record keeps each run under its story and its plan, so a story runs in a plan beside its run of no
  plan, or of an ended plan, whose task works another of its issues, and neither run takes an issue the other works.
  A running plan holds its stories until it ends: a Start of no plan on such a story is refused as PlanRunning naming
  the plan, unless it names that run as above, and another draft over it names the story as held (STORY_HELD). An order
  drops the story's runs of ended plans that have nothing at work. A story with two runs shows the one that runs, of
  two that run the run of no plan, and of none that runs the newest; a stop without a run named stops that one. Every plan path names its plan: `/projects/{project}/plans/{plan}` and the
  paths below it answer that plan alone, NoPlan for an id the project does not hold; `/projects/{project}/plan` is no path.
- **The issues a split makes in a story of a running plan join the plan; an issue made in any other way does not.** The
  plan's mark is noted in the work record with the join, then written on each new issue, then one write of the record
  adds one SCOPE_CHANGED, which names the story's issues of the plan and the new ones, and holds the new issues back in
  the story's run; those nothing blocks are offered in the same write, where the tracker told their waits, else at the
  next pass. They are placed, started and given a key of the plan's stock as its others are. The join is refused before
  an issue is made where the plan does not run (PlanNotRunning), where the story's run in it is missing, stopped, halted
  or over or builds nothing (NotInPlan), and while a save of that run is in flight (Busy). A run that is over without
  having been stopped takes issues made meanwhile. Where the plan ended or the run was stopped after the issues were
  made, where another plan holds an issue, or where the issues are too many for one event of 256 KiB, they stay in the
  backlog state outside the plan, without its mark. A join a stop cut off is finished at the planner's start and at each
  pass over the offers, before any noted mark is cleared.
- **A plan is drafted from chosen issues and released as a plan of its own.** A draft is a plan in state DRAFT under an
  id of its own; each change of it is one DRAFT_CHANGED event that names its whole scope, each issue with its story or
  none, and the bounds the work rules give at that time. A draft names each open check over the board read now: an issue
  the board does not hold, one its story does not hold, one outside the workflow's backlog state, one without an
  estimate, a dependency not built that neither the draft nor a running plan holds and that stands in no working state
  (settled by taking it in or leaving the issue out, nothing else; one in review or later is built and holds nothing,
  in the draft's picture too; one in a working state, worked here or by the planner of another computer, is waited for
  in the plan), an issue another running plan of the project holds (settled
  only by leaving it out), and an issue whose story another running plan holds, by its run or by its scope before its
  runs are ordered, judged again where the release's start is recorded (settled only by leaving it out);
  a sub-issue counts as held with its parent, and an issue as held with an open sub-issue of it, which the draft's plan
  would place as its step. A draft's answer also carries its plan as a release now would start it: the start the release
  would write is folded over a copy and placed by the running plan's scheduler, on the one board the checks are judged
  on. An open issue of a draft counts as ready to start; an open check stops no placement, and an issue that waits for
  one outside the draft, on the board or not, has no time. Nothing is written for it. The release is refused as
  DraftEmpty for a draft of no issue, as FunctionsNotOffered where this machine's Porelo lacks a function the plan's
  tasks need, read before the open checks, and as DraftNotReady with the open checks while one is open; none changes
  anything. Otherwise it is one PLAN_STARTED under the draft's own id that names the whole scope and the end and the
  bound on tokens the person released, never a SCOPE_CHANGED: the released plan keeps the draft's name and never joins
  another plan. The release names its `end`, later than now and at most 168 hours after it, and its `tokens`, a whole
  number from 1,000,000 to 100,000,000,000; a release without either, or with one out of range, is refused as
  InvalidSettings before any mark is written, a wrong end also for a plan the project does not hold. The draft answers
  what its release has to name, computed at each read and never written: the first tasks, those held back, one reading
  and, for each further round, a rework and a reading of each issue an agent works, the starts of the plan's deputy and
  of its assistant, the repositories and the issues a person works. An issue that waits for another story's counts as
  held back, as the release's order holds it back. The running plan counts what it still needs by the same rule. A plan
  that is no longer a draft is not released again. A DRAFT_CHANGED changes nothing of a plan that is no draft.
- **The person chooses each story's work mode in the draft.** The draft answers, for each story and issue of no story
  whose order would be made, the modes its work rule names and the one chosen: the person's choice, else the mode a
  plan takes by default, the unattended mode where the rule offers it, else its first. A put names the choices whole,
  each checked against the work rules before anything is written; one for a run the draft does not hold or a mode its
  rule does not offer is refused as InvalidSettings. The choices stand in the DRAFT_CHANGED that sets them and in the
  release's PLAN_STARTED, so a stop between the release and an order makes the order in the mode chosen; a run taken
  out of the draft loses its choice. The release counts and orders each in its mode; a choice the rules no longer
  offer stays shown and refuses its order, never made in another mode.
- **Where the work rules ask for an analysis, a draft is analyzed whole before its release.** When a rule asks for a
  story's analysis or estimate, creating or changing a draft that holds a story makes the draft's analysis of its
  stories, in the plan's chat `plan-<id>`, which the released plan keeps; the person starts it from the analysis page.
  A change of the draft's stories ends that analysis, an accepted one too, and makes a new one; a draft of issues of
  no story alone has none, and a draft whose id gives no chat name is refused as InvalidSettings with nothing written.
  The analysis's agents set the plan's order in their result: each move of an issue and each blocker between two of
  its issues becomes a revision of the draft by the planner, one DRAFT_CHANGED naming the agent that keeps the draft's
  modes, with no answer of the person; the draft keeps those blockers, and its plan is placed by them. An order that
  meets a change of the draft is formed anew on the changed draft; where the draft changes each of three times, or
  cannot take the order any more, the result is refused with that reason, which its agent is told and the analysis page
  shows. While nobody can tell how the draft stands, as while the installation cannot be read, the order is tried again
  at each poll before another agent's result is taken, and `waiting` names the agent and the reason until it is applied
  or refused; without a homeserver, which nothing brings back by itself, the result is refused at once. A lane's agent
  also gives the most sub-agents that make sense for its own lane, a whole number from 0 to 4, in the same member
  `order` of its result; a reviewer of the whole set has no lane and is refused one. The draft, its release and the
  plan keep each lane's figure until the draft's stories change; a later result of the same agent replaces its own.
  Once one lane has a figure, the plan and its row in the list name every lane's most, 4 for a lane without one. A stop
  between taking such a result and its revision applies it at the next start, once. Until the person accepts the analysis the
  draft names the open check ANALYSIS_NOT_ACCEPTED, and its release is refused as DraftAnalysisNotAccepted, or as
  DraftNotReady beside other checks. A draft whose analysis could not be made stands all the same and names
  ANALYSIS_NOT_MADE instead, with the reason in one sentence for the person; the log has the whole cause. The person's
  next read of the draft and its release try again, one make at a time per project, wherever no analysis of the
  draft's stories as they are now stands; an agent's read and the plan list make none. The reason is kept in memory
  alone, so after a restart the check stands without one until the next try. A draft deleted while its analysis is
  made has it ended. The acceptance moves each issue its analysis was made for that stands where an analysis rule takes
  from to that rule's done state; an issue in the backlog stays, and so does one whose analysis the person rejected or
  that nobody analyzed, one added to the draft since among them, also after a restart. At the release, after the marks
  and before the plan starts, the draft's blockers are written to the board, each issue's added to those it has, so they
  hold their issues as any blocker does. The work record notes which blockers the release adds before they are sent. A
  release that is refused, at any point, takes each of them off the board again beside clearing its marks: at once, or,
  where the tracker did not tell how the write ended or a stop of the planner cut it off, once the queue knows it. It
  works them out on the board read then, behind the saves of these issues made before it, so a blocker that stood before
  or that a person added since stays, and the log names each one taken off. One the release never sent, or whose write
  was refused as its issue had changed, is not the release's: where it stands on the board a person set it, and it
  stays. A later release of the same draft takes off what an earlier refused one added and it does not need; a plan that
  ran keeps its blockers. A released, deleted or changed draft takes nothing more from its analysis. A story's analysis
  made at a Start is ended when the run's write fails, when a new Start replaces its run, or when its run is stopped,
  unless the person accepted it.
- **The person drafts, changes, deletes and releases a draft over the plan paths.** `POST /projects/{project}/plans`
  makes a new draft under an id the planner makes, as every plan's id is made, so two windows never draft under one
  id; `GET`, `PUT` and `DELETE /projects/{project}/plans/{plan}/draft` read it with its checks over the board as last
  read, set its issues at the revision seen, and delete it; `POST /projects/{project}/plans/{plan}/release` releases
  it at the revision seen. A task may read a draft, which is not to be acted on; only the person changes or releases
  one. A deleted draft ends as one PLAN_ENDED with the reason DRAFT_DELETED before it ever ran; its log is kept, and no
  plan path answers it after. Without the homeserver every one of these paths is refused as
  PlansNeedHomeserver before its request is read, changing nothing.
- **A draft is named by when it was made.** `getDraft` and `listPlans` answer `made`, the time of the draft's first
  change, which no later change moves.
- **What a draft can release is answered before anything is picked.** `GET /projects/{project}/plan-candidates`
  judges every issue of the board the store holds as a draft that holds it alone would be, by the same rules as a
  draft's checks. It is the person's read; a task's call is refused.
  - Each issue is judged with the first story of the board that lists it or its parent, or with none. Each names its
    estimate, whether it is built, whether a draft can release it (`ready`), and what stands against it.
  - A blocker a draft would be refused for leaves the issue ready only where that blocker is ready itself, followed
    through its own blockers. Blockers that wait on each other end the search, and are ready together where nothing
    else stands against them.
  - An id two issues share stands once, as NOT_ON_BOARD, and is never ready.
  - `planField` says whether the board has the text field `Plan`; without it no draft is released, whatever `ready`
    says.
  - With `text`, split at blanks, only the issues are answered in which every part is found as a part of a word,
    without regard to case, in the story's number and title and the issue's number, title and text together. The
    judgment of an issue does not depend on what the text leaves out.
- **A run keeps an issue it has started on by the issue, not by the story it stands in.** A person may put the issue
  into another story, or into none, at any time: its task goes on, its result and the stages after it are written to
  the issue. The story it joined starts its other issues and leaves this one out, named with the run that goes on with
  it, so no second work starts on it. A warning on the story it left holds nothing of it. An issue a run has not
  started on yet goes with its story, and the old offer of it starts nothing. A run still ends when its issue moves to
  another repository or when the story it was started for is gone.
- **A release orders each story of the plan by itself into it.** Right after the PLAN_STARTED, each story of the
  scope is ordered with its chosen issues alone, toward the state its backlog leads to, as a Start that names the
  released plan; an issue a person works is left out of its story's order, and a story a person works wholly is refused
  at its order as before. A task of a plan takes the unattended mode wherever its rule offers it, else the rule's first
  mode: at the order, at a reading and a rework after an end, at a reviewer and at a rework chosen without a mode, so
  the plan goes on with nobody pressing. A Start the person presses from the board keeps the rule's first mode. The run an order makes names that plan, and the write of the run carries
  one RUN_ORDERED event of the plan. A story refused at its order is named with its refusal in the release's answer and
  written as one RUN_ORDERED with the reason ORDER_REFUSED; the others run. An issue of no story is ordered the same
  way, as a story of that one issue under the issue's own id: its run is keyed by the issue, and the board its run is
  ordered and followed on carries that story beside the board's own, for reading alone; nothing is written to it, and
  a version check reads the id as the issue's. The story's and its work's views under the issue's id read the same
  story, so the run's work names its issue and title; the board the window lists stays the store's own, with the
  issue among those of no story. A person who hangs the issue into a story while its run works leaves the run a run
  of no story until it ends; the board then shows the issue in that story. Only a tracker reference can stand as such
  a story's id: an issue of no story of a local directory, whose id cannot, is held by the plan and refused at its
  order as IssueOfNoStory. The offers start as
  every offer does, an attended one when the person presses it; all of them draw their keys from the plan's one stock,
  `planner/<plan>`, which the window signs at the release for exactly the sentence the person read: the plan, at most
  how many tasks, until when and in which repositories. When the plan needs more, the person releases it by one press,
  once for the whole plan: that sentence names the unused keys the stock holds after the press, the keys left among
  them, and the window tops the stock up to that number; its issues that wait for a key are then one item of the plan
  in `needsYou`, no item each. When the planner stops between the release and an order, its next opening of the project orders, once, each story of a released, running plan that neither a run of
  the plan nor a RUN_ORDERED names; an order that failed for a store or a record that could not be reached is not
  written, so it is tried again: by that opening, and after it by the looks at the offers until it is made or
  refused for good. Where Porelo lacks a function the plan's tasks need, that opening orders nothing: the looks at the
  offers order those stories once every function is offered.
- **Work goes only to a machine whose Porelo offers what it needs.** Every run needs the functions TaskControl,
  TaskReports, TaskHistory, TaskCertificates, Projects, Gate and Machine of Porelo's contract; a start that names a
  conversation needs Messaging too, as an order that replaces a run of a running plan does, and one that is given files
  needs TaskFiles. The planner reads the functions from Porelo's Describe before an order of a story's work, before a
  release and in each pass over the offers in which an offer waits for its start. An order and a release are refused as
  FunctionsNotOffered, which names every missing function at once, before any finding, mark or run is written. An offer
  waits with FUNCTION_NOT_OFFERED: its issues are not taken, nobody is asked, a take it already had is given back after
  the usual period, and it starts by itself once the function is offered. A rework sent back to a task that cannot go on
  becomes a new task of the plan's conversation, so its functions are judged again once that is known, before its issues
  are taken. A start sent before the planner stopped is looked for though a function is missing. Where Porelo refuses a
  Start for one of its inputs, the functions are read anew, as Porelo may have been exchanged meanwhile, and the offer
  waits only where one is missing. A Describe that fails or does not answer in time says nothing: it holds and refuses
  nothing, and the planner's log says why, once for each change. The starts of an analysis are not checked.
- **Work starts only with tools the project releases.** Each start names exactly the tools its role names in the work
  rules, and none for a role that names none, so no task takes the project's whole release by default. Before an order
  writes a finding or a run, before a release writes a mark, and before an analysis starts, is started again or is
  extended, the planner asks Porelo's CanStart once for each different role with tools the work uses: the one ordered
  and those of the readings and reworks after it, or those of the analysis's agents. It is refused as ToolNotReleased
  for the first role whose tools are not released, or were not judged because Porelo does not find the project's file,
  does not answer or is too old to judge them. Anything else that stands against a start, such as a missing credential,
  is not judged there. Each start of a role with tools, an analysis's agents included, asks once more whether Porelo is
  new enough, since an older one drops the tools and gives all the project releases. A file changed afterwards is judged
  by Start itself, and the issue asks the person as for any refused start.
- **The release gives an issue and its blockers to one task where all of them go there**: an issue whose every open
  blocker is among the issues the release orders for the same story and repository, directly or through each other, goes
  into the task of those blockers. The task names its issues in the order of their blockers, and its order says which
  comes after which, so its agent builds each on the work before it and no sub-agent works one beside its blocker. They
  share one start, one key and one end; each is read by itself, and the later one waits for no review of the earlier.
  The blocked-by link stands until the blocker counts as built, and holds neither the task's start nor a reading or a
  rework. An issue keeps waiting as below where it also waits for anything outside that task, where the release does not
  order its blocker, as one a person works, where the blockers form a cycle, where only one of the two was built before
  or each in another task, since a rework goes to the task that built it. An offer judged anew before its start is void
  where an issue of it waits for anything else by then, a blocker named since the release included; its issues then wait
  in the run, each for a task of its own. After a task that failed, the person starts each of its issues again, the
  blocked one once its blocker counts as built. Only a release does this: a Start from the board that names a blocked
  issue is refused.
- **The order of a task that builds or reworks names the blockers of its issues**, since an issue's own text may say
  to wait for one whose link is gone. It takes them from the board and from what the runs keep of waiting issues. Each
  is named as done, with the repository, the last commit of each landed branch, five branches at most, and the pull
  request of its last build where the record holds them, or as not done where the issue starts without it; a state the
  workflow lacks is not named. It carries no text of another issue. It names at most 20, those not done first, fewer
  where the order is near its limit, and counts the others; an order with no room left goes without them, which the log
  tells. A blocker whose link went outside a plan, and one the assistant added to the plan alone,
  is not known there. A reading's order names none.
- **Any other issue of the plan that only a blocker or a wait holds back waits in its run.** The order offers the
  story's other issues and keeps the waiting ones as held back in the same run; where all of them wait, the run is made
  with no offer. Waiting is not built, and asks nobody. Once every blocker counts as built, and the tracker answers that
  everything outside the board the issue waits on is done, the planner offers the issue in that run by itself, and it
  draws its key from the plan's stock; after a restart too. An issue held for any other reason, such as a warning on it,
  one a person works or one in another state, has its order refused.
  - The run keeps which issues each waiting issue waited for and which of them it saw done, since the link is gone once
    the blocker is done. It looks after each save and each read of the tracker. A blocker sent back to a state where it
    no longer counts as built before the Start of the issue's task is sent holds the issue again; a blocker the person
    takes off the issue before it was done holds it no more. A blocker deleted from the board holds the issue until its
    link is taken off.
  - Where one issue of a task not started yet is no longer the plan's, as its `Plan` field was cleared or someone else
    took it up, the offer is void and the task's other issues wait in the run, each for a task of its own.
  - A sub-issue the plan lists that waits for its own issue, directly or through others, is placed after that issue; any
    other open sub-issue is placed as a step of its issue. An issue does not wait in its building or reading for a
    sub-issue not begun that waits for it.
  - An issue that waits counts in the keys the plan wants from the release on, unless its `Plan` field no longer names
    the plan or a warning holds it or its story.
  - Nothing that waits in a plan that ended is offered.
- **A plan's new tasks are started in the plan's chat**, `plan-<plan id>`, a conversation of the project in Porelo: the
  start names it as `conversation`, the order's text names it to the agent, and every answer of a plan carries it but a
  draft's and that of a plan whose id is too long to name a chat, whose new tasks the planner refuses. In the chat are
  the builders, the readers of landed work and a rework that is a new task from the default branch. Not in it are a
  reader at another task's waiting push, one at a pull request and a rework that goes on in an open pull request as a
  new task, since nobody has reviewed what they read and none of it may reach a room or another agent, and a task
  started again, whose start names no chat. A run in no plan names none, and no task moves between chats. Where Porelo ends a start with the reason `conversation_being_taken_out`, the offer waits and is tried
  again at the next passes, with Porelo's words in the board's `planHeld` as CONVERSATION_UNREACHABLE, which keeps no
  other offer and is not written to the plan; while the homeserver is being taken out, an offer whose issues were given
  back takes none again; `vault_needed` and `vault_locked` wait for the locked vault, told there as VAULT_LOCKED; any
  other reason, `conversations_unreachable` among them, asks the person with Porelo's words. While the homeserver is
  missing, or the installation cannot be read, no offer of a plan's run is handed to Start: it is held as NOT_PLACED,
  and one whose Start was sent before is looked up by its key. Where the window can open chats, the plan view
  has the link Open chat beside the plan's name; why a chat does not open is said by the window itself.
- **A start short of memory waits by itself.** Where Porelo ends a start with the reason `memory_short`, too little of
  the memory the host gives the person is free: the offer waits under the same key, asks nobody, and is shown in the
  board's `planHeld` as MEMORY_SHORT in Porelo's words, which keeps no other offer and is not written to the plan. Before
  its next take the planner asks Porelo's CanStart whether memory is still short; while it is, or Porelo does not answer,
  no issue is taken and no start is sent, and a take that stands is given back after one polling period, so the issues do
  not move back and forth. A plan's deputy that is refused so uses up no try and goes out again at the next look.
- **A start whose agent is not signed in waits by itself.** Porelo refuses a start as `SignInNeeded`, or ends it with the
  reason `sign_in_needed`, while the agent has no sign-in for the provider of its model. The offer waits under the same
  key, asks nobody, and is answered as `signInNeeded` with the agent; the project's `planHeld` names each such agent
  once as SIGN_IN_NEEDED, also for a story's run in no plan and without the person's assistant, which the board shows
  itself; that keeps no other offer and is not written to the plan. One refusal speaks for every offer of the
  same agent and model. Where the reason `sign_in_needed` comes for an order that names no agent, the person is asked.
  - Before the next take the planner asks Porelo's AgentSignIns, once a pass for all of them. While Porelo calls the agent
    not signed in, or does not answer, no issue is taken and no start is sent, and a take that stands is given back after
    one polling period.
  - Porelo calls an agent signed in for any of its providers, so a start may be refused all the same. Then, as where
    Porelo cannot say, the start is tried again after 5 seconds, and after each further refusal after twice that pause,
    at most 5 minutes, times `retries`; another answer about the agent sends it at once. Here too a take that stands
    is given back after one polling period, as no task runs; each later try takes the issues again.
  - A plan's deputy or assistant waits in the same way, uses up no try, and says which agent it waits for.
- **Every plan has an end and a usage bound**: the draft proposes them from `plan: {hours, tokens}` in
  `stories/work.yml`, else 12 hours and 600,000,000 tokens, cache reads included, and the person releases them. Hours
  outside 1 to 168 or tokens not above 0 are a load fault of the work rules, and the plan takes the built-in bounds. A
  running plan keeps the bounds it was released with; a later change of the work rules changes none of them, only
  `setPlanInputs` does.
- **Each repository has one responsible agent**: `plan: {owners: {<agent>: [<repository>, ...]}}` in `stories/work.yml`
  names them, and a plan keeps the owners it started with; with its placements it answers their agents, so the window
  gives each one a color that stays. A repository no agent is named for is a lane of its own, named by the repository,
  so a project without owners places as before. An owner naming a repository the project does not hold, or a repository
  under two owners, is a load fault naming both, and the plan takes the built-in bounds.
- **A plan ends** when the person ends it (`POST /projects/{project}/plans/{plan}/end` with the revision seen); once
  every issue of its scope stands in the workflow's review state or later, or is closed, a rejected issue included, as
  nobody brings that one to review any more; or when its end time passes. The second is judged on the board at each look
  the plan takes at it, after a save and after a read of the tracker, so a move made on the tracker ends it too, and
  never on the tasks: a plan whose tasks all ended runs on while an issue stands before review, so its reading and its
  rework still start. An issue the board does not show keeps the plan running, since a read that lacks it does not say
  that it is done. An ended plan never runs again, also when an issue leaves review, and no write takes a plan whose end
  time passed as running, so a later end set then is refused. A clock that steps back starts none again: a time earlier
  than the plan's last event, or than an end this run of the planner found passed, is never taken as now. Running tasks
  run on, and nothing more of the plan starts, neither a group not started nor a rework or a reading; such work joins a
  later plan only by that plan's release, or is started from the board. The end also ends the plan's stock of keys; a
  story that ends or is stopped before leaves the stock to the others.
- **A blocking reading of a running plan leads to its rework by itself** while reading rounds are left, with the
  findings and the Reworking rule's first mode and model, as the person's choice of a rework without words does. The
  person is asked after the last round, when the findings cannot be read, and when no rework can follow. A run of no
  plan, or of a plan that ended, asks the person at each blocking reading.
- **Of several findings blocks in one answer the last is taken**, where each can be read and all name the same blocking
  findings. A blocking finding is told by its file and line, and by its words too where it names no line or another one
  blocks at the same line. Where the blocks may disagree on that and at least one can be read, a running plan reads the
  work once more by itself, with one certified key of its stock; when none is left, that reading waits and the plan asks
  the person for keys after one polling period, under NO_CERTIFIED_KEY. If the second reading's findings cannot be read
  either, and for an answer with no readable block, the person is asked.
- **One more round of a stopped reading begins with the rework of its blocking findings**, in the Reworking rule's
  first mode and model, and the new work is read next. Where the findings could not be read, or no rule takes the issue
  to a rework, the same work is read again.
- **A released plan holds its issues in the tracker's text field `Plan`**, which reads `<host id>/<plan id>`: the
  host id is the planner's own opaque id, made once and kept in its state folder. Before the release's PLAN_STARTED,
  the draft's mark is written on each of its issues that lacks it, through the store's field write and checked
  against the board the draft was judged on, as one group holding no lock; the plan starts only once every one of
  its issues holds it. A mark that cannot be written leaves the draft a draft and clears any mark it wrote: an issue
  changed since the read answers ItemChanged, an issue whose field names another plan or holds any other text
  MoveNotAllowed naming the issue, and the planner never writes over it; the draft already shows such an issue as
  HELD_BY_PLAN. A plan starts only an issue whose field names its host and itself, whatever state the issue stands
  in: one whose field was cleared or written over by hand, or that another planner marked, is lost to the plan's
  offer. **A project whose board has no text field `Plan` releases no plan**: its draft shows the check
  NO_PLAN_FIELD, so it is not ready, and a release that still meets the missing field fails closed with
  MoveNotAllowed, whose reason names it, until the field is added to the board. A project kept in a local directory
  keeps no field `Plan`, so it releases no plan either, its drafts showing the same check; nor can its issues be
  ordered as runs of no story. Once a plan ended - by the person, by its time, with every issue in review, or as a draft
  deleted - the planner clears the field on each issue of its scope that is not built, at the person's end and at each
  pass over
  the project's offers, looking up the ended plans' own issues only, and reading the board only while an ended plan
  is left that it has not cleared since it started; an issue that counts as built and is not rejected
  keeps the field, and a field that names another host or plan is never touched.
- **Every change is an event** with its revision, time, maker, reason code and text, the rule where one applies, its
  subject and what changed: each start, end, stop, gate wait, landing, attention and save of a run of the plan, the
  plan's start, a placement, each move of an item of the scope and the plan's end. The maker is a
  kind: a call over the person's socket is the person's, a signed call a task's, named by its role and the offer of
  the written story's run that names the task, and a change made in no call the planner's. A task's call that no
  offer, or more than one run's offer, names is given to no maker: its write stands, its events are not written, and
  the log says why. A deputy's or an assistant's write that names no reason code is refused as ReasonMissing before
  it stands. The events and the plan's file name ids of runs and offers, never a container, machine, task label, path
  or account.
- **An answer in the person's place is kept with the work record**, by plan and issue: how often the deputy gave each
  answer, and the last one with its time, its words and the reason the issue had asked for. The plan's events are
  trimmed, so neither is read from them. Who calls, whether the plan runs and is not held, the versions seen and
  whether the answer fits are judged in the hold of the record that writes the answer, and every refusal leaves the
  record as it was. The item's mark is new each time the issue asks anew or a task of it moves on, so an answer to
  what no longer stands is refused with `ItemMoved`. The same answer of the same caller on the same versions counts
  once and names the revision of the first. The answer stands until the next one or until the issue asks anew; the
  counts stay as long as a run of the plan does. Each answer is one event ATTENTION_ANSWERED per issue it answers for,
  whose maker is the deputy's task by its role and offer and whose reason is the answer with the words given; one that
  leaves the issue to the person closes nothing in the plan's report. An answer whose event cannot be written is refused
  with `WorkRecordUnavailable` and does not stand. An issue's work names the last answer of the deputy of the plan it is
  worked in, one that left it to the person too, while that answer stands; the person's own is not named. Each answer
  of the deputy is also kept, in the same write, as one of the acts the plan names of its deputy.
- **A plan's running work names for each item the answers its deputy may give now**, with the versions they are checked
  on: exactly those the judge of an answer would take, so none in a plan that is held and none before the plan's first
  pass after a start, when a deputy's answer is refused as `Busy` because nobody knows yet whether the plan is held. In
  a plan that reached a usage bound of its own `LEAVE` alone is named and taken. An issue that waits for a certified key
  is listed with no answer, and an issue the board no longer holds is left out, since it has no version to answer on.
- **The rule of an event is the work rule its change was judged by**, named by its working state: a run's order into a
  plan and the plan a Start makes name the state they start, and the save that takes an offer's issues into work names
  the state it takes them to. A move by a call or on the tracker, a person's own decision, a hold and an end are judged
  by no work rule and name none; nor does any other save of a run, whose mark does not name the offer it follows.
- **A task's landing, its stop and an end that did not finish name the issues of its offer** in `issues`, as the run's
  order names its own; issues too many for the size of an event are left out.
- **An issue a save of the planner made in a story of the plan is one event** (ISSUE_CREATED), written with the save's
  number as its moves are, so it is told once. Where the tracker's answer was lost for two or more creates of one save,
  the issues of those are not told as new.
- **The time the planner did not run is one event of each plan that ran then** (PLANNER_AWAY, its `from` and `to`),
  written as the project opens after a start. The planner writes the time each minute it runs and as it stops; a first
  start and a clock set back tell nothing. A planner that ends unexpectedly within its first minute has not written its
  time yet, so the next start tells the longer absence again.
- **Moves are read from the boards the planner notes**: at a plan's start the board as it stands, after each save of
  the planner the board the save left, after each read of the tracker (a poll or a refresh) the board it found. What
  a save's board shows moved against the board noted before is the maker's of the moved issue's story, named within
  that story's run first (reason MOVED); a run's save the store wrote is told once by its run (SAVED) and only noted.
  What a read finds moved is what no save of the planner made, the maker OUTSIDE (MOVED_OUTSIDE). A read is held while
  a call that can save writes to the project or a run's save is marked, and told once that ends; a board the store no
  longer holds is not noted. While no plan runs, no save or read reads the plan or the board.
- **A plan reads the saves that ended, by their number**: each save of a window or a task that ends gets the next
  number of its project, in the same write that ends it, and is kept with what moved: each item's state before and
  after, its maker and its reason. No save asks whether a plan listens.
  - The plan notes in its own log the number it read last, with the events it wrote for it, so a stop between the two
    loses none and writes none twice.
  - Each event's change names the command in `save`; the board's note passes over a move so told, and over a move of an
    item that a save still open may have made.
  - A plan reads from the number that stood when it started. Saves kept no more are told by the board's note alone,
    with a line that says so.
  - A save of the local directory store is numbered as well, in memory.
  - A run's save is told by its run, except for the moves the planner makes itself by a work rule.
- **The planner's own moves name their work rule**: after a task's end, a stage's result or an accepted analysis the save
  keeps, for each issue it moves on, the working state whose rule it follows, and the plan writes one event per issue.
  - Its maker is the planner, in whosever call the save was made, and it names the rule and the states from and to.
  - A take into work and a story that follows its issues get no such event.
  - A save refused in part tells the moves that stand, once; one that wrote nothing tells none.
  - In a tracked project they are kept in the outbox, so a stop before the plan's event loses none. The local directory
    store keeps them in memory alone: a stop between its write and the event leaves the move without one.
  - A plan that ended still takes the moves its own tasks leave.
- **The comments that name the task on what it changed are a save of their own**, queued in the same write that ends
  the task's save, so a rate limit or a stop delays them and loses none.
- **After a restart the first read only notes the board**: a move made on the tracker while the planner was down is
  absorbed without an event.
- **A run's events are written with the work record**, which numbers and commits them; a change of the plan alone, as
  its end, is committed on its own under the record's lock.
- **A plan's groups are placed by deterministic list scheduling** at each write of a run of the plan and at each change
  of its inputs, from the board as last read, the work record and the plan's inputs; the caller gives the time, and
  equal inputs give equal placements. A group is one open issue of the plan's scope, named `<story>:<issue>`, or
  `<issue>` for an issue of no story, which weighs by its own priority where a story's issue weighs by its story's. Its
  lane is the agent responsible for its repository, with a row for the agent itself and one per sub-agent the plan's
  inputs give the lane (`sub-agent 1`, `sub-agent 2`, ...). Each row works one issue at a time, and an issue goes to
  the row of its lane free first, the agent's own row on a tie. Porelo's task works one story's issues in one
  repository, so a lane's rows work at any time only the issues of the one task its agent runs: the sub-agents take
  the task's other issues, and an agent with several repositories, or several stories in one repository, works their
  tasks one after another, each task's issues together while one of them is ready. A lane runs one task at a time
  per plan: each plan places its own groups on lanes of its own, so two plans of one project start tasks on one
  repository, and with one agent, at the same time. An issue takes its estimate (the
  person's remaining estimate first, else the board's), a tenth longer on a sub-agent's row; one without an estimate
  counts zero minutes.
- **An open sub-issue of an issue of the plan is a step of that issue**, its own group `<story>:<issue>:<sub-issue>`
  (`<issue>:<sub-issue>` under an issue of no story) in the issue's task on its agent's lane, placed before the issue's remaining work, which follows it on the same row; the
  issue keeps its estimate less its open steps' minutes, at least zero, so its start to its end is its whole estimate. A
  closed sub-issue places no step. An early delivery, such as a contract another issue needs before the whole issue is
  done, is such a sub-issue: an issue blocked by it starts at the step's end, one blocked by the issue at the issue's
  end. A sub-issue of an issue outside the plan still holds what it blocks without a time.
- **An issue takes its steps beside its build, each placed as a group of its own**, `<story>:<issue>@<kind>`
  (`<issue>@<kind>` for an issue of no story), in the issue's task on its agent's lane:
  - **The order**: the plan's reading (`PLAN_READING`) before the build, then the code's reading with its fixes
    (`CODE_READING`), the native build and the VM run (`VM_RUN`), the push (`PUSH`) and the forge's Build
    (`FORGE_BUILD`), each straight after the step before it.
  - **Readings**: a reading is done by a sub-agent of another model and stands on the sub-lane `readings` of its
    task's lane, while the task holds its lane. The task starts with its plan's reading, which waits for what the issue
    waits for; only an issue's own group starts a task. An issue worked after its sub-issues has its plan read before
    its first sub-issue.
  - **Time**: the readings and the VM run lie inside the issue's estimate, which keeps its build the rest, at least
    zero; the push and the forge Build follow it.
  - **Waits**: an issue waits for its blocker's push, and for its forge Build where the blocker lies in another
    repository; such a blocker takes the raise of its pin (`PIN_RAISE`) after its forge Build.
  - **Which issues**: an issue at work takes only the push, the forge Build and the pin raise; one held, without an
    estimate, at its gate or worked elsewhere takes none.
  - **Minutes**: each step's minutes by the issue's size come from `plan: {steps: {<kind>: {<size>: <minutes>}}}` in
    `stories/work.yml`, `*` standing for every size; a kind named there replaces the built-in one, and a size the kind
    does not name takes no such step. A kind not known, a size not known or minutes outside 0 to a week are a load
    fault naming them, and the plan takes the built-in bounds. The built-in minutes:

    | Step | XS | S | M | L |
    |---|---|---|---|---|
    | `PLAN_READING` | | | 10 | 15 |
    | `CODE_READING` | | | 12 | 20 |
    | `VM_RUN` | 10 | 18 | 20 | 37.5 |
    | `PUSH` | 5 | 5 | 5 | 5 |
    | `FORGE_BUILD` | 15 | 15 | 15 | 15 |
    | `PIN_RAISE` | 10 | 10 | 10 | 10 |

  - **Ends**: a story ends with its last step, and an issue of no story too; a plan still ends once every issue stands
    in review, its forge Builds and pin raises then still placed, as its tasks go on.
  - **The picture**: it draws one bar per issue, from its first step's start to its last step's end; the steps stand in
    the plan's answer alone, and a need of a step is shown as a need of its issue.
- **What decides**: blockers come before any order; then, among the groups a lane could take, the plan's order of its
  issues as the person set it (`issueOrder`; a step takes its issue's place, an issue the order does not name comes
  after those it names), the board's priority, the longest chain of work that waits for the group (the critical path), and the lower
  issue id. A group starts when its blockers ended, its lane is free and the WIP limit, the most tasks at work at once,
  leaves room (an issue of a task already at work counts no further); the limit counts the same groups when it decides
  what starts now and in the forecast after. A group at work ends its whole estimate after its task's start, or by what
  was set as left of it, and a late one is taken to end now, so what waits for it moves with the time. A group at
  work or started holds its lane and its place under the limit for at least a minute, so a late or unestimated one still
  counts. A group whose work waits at its gate, or that a wait the person named or an issue outside the plan holds, has no time,
  takes no lane and starts nothing; what waits on it has no time either, and a story with work of no time has no
  forecast end. A group no run of this planner works starts nothing but keeps its minutes in the forecast. Work waits at
  its gate until it landed, a rework's push after an earlier landing too; an issue whose newest work landed is done and
  no longer placed, in review as well, while an open part of it keeps a group of its own. Readings and reworks are
  offered at once. One of an issue whose work landed shows its group as AT_WORK on the sub-lane `readings` from its
  start, for the minutes of a code reading and at least until now, or as WORK_LANDED while it is only offered. It takes
  no lane and no place under the limit, and what waits for the issue is timed by its end. A planner that starts over a
  running plan places it anew with its first read of the board.
- **Each placement says why it stands there**, and whether its group starts now (`startsNow`), with its forecast start
  and end where it has a time: AT_WORK for a group at work; for a group starting now, the first of STORY_ORDER,
  PRIORITY and CRITICAL_PATH that decided it over another group of its lane, ISSUE_ID when only the issue id did, and
  LANE_FREE when no other group of its lane could start; for any other what it waits for: BLOCKED_BY, ELSEWHERE,
  WAITS_AT_GATE, LANE_BUSY while its agent's lane works another issue or task (before UNESTIMATED, as a busy lane is what keeps it
  now), UNESTIMATED, WIP_LIMIT while the limit is reached, or
  the STORY_ORDER, PRIORITY, CRITICAL_PATH or ISSUE_ID by which another group of its lane went first. The placements
  stand in an order that reads no clock: at work, starting now, later by their start, then those without a time. A
  reader ignores a placement kind it does not know. A step names its issue's group in `parent` and its sub-issue in
  `step`. A placement names in `needs` the groups whose end it waits for, never its own steps, and in `critical`
  whether it lies on the chain of waits that sets the plan's last end: from the group that ends last, back through the
  blocker or step that ended at its start, else the group before it on its lane. A plan written before these were
  placed reads without them, and its next placement writes them once.
- **The plan's placements drive its offers**: while a plan runs, an offer of a run in its scope is handed to Porelo's
  Start only while the plan places one of the issues of the offer's task, of its story in its repository, to start
  now on its agent's own row; the offer's group is that issue's, else the task's issue placed first. Until then it is held back, unchanged, with its placement's reason, and offered
  by itself, with the settings the person chose, at the first pass after the plan places it: a pass that holds a
  group back comes back by itself every few seconds, and a task's end, another write of a run, a change of the
  plan's inputs or the plan's end wakes the starter at once. An offer not started that the plan no longer places is
  taken back; an offer whose Start is in flight stays and keeps its own answer, and a started task is never stopped
  by a placement. An offer the person pressed for, one of work at its gate (a reading or a rework), one of a group
  the plan counts done and one the planner does not start are not held back. With no running plan every offer
  starts as it waits. An order whose groups all wait answers no task, which is no refusal: `orderStoryWork` lists
  them in `held`, an offer the plan has not placed yet among them, and the project's `getProjectWork` lists each held
  group on its run. A story's work names in `groups` each group the running plan places of it, with its lane
  and the reason of one that waits.
- **An offer's issues are taken on the board before its Start**, so where the planners of two persons carry one project,
  a group is worked by one of them. Right before Porelo's Start, after the holds are read and the plan placed the group,
  the planner moves the offer's issues that stand in a state its rule takes from to the working state, by one write the
  store checks against the versions read just before, holding no lock of the work record; the take is kept on the offer,
  and the record keeps that the Start is sent before it is sent. An issue that stands in the working state with no take
  of the run on it is another planner's: the offer is voided quietly, asks nobody, and the plan places the group
  ELSEWHERE; a take refused because an issue changed reads it anew and judges once more. A store that is busy or
  rate-limited keeps the offer waiting for a later pass; a take that may have written in part halts the run, as any save
  does. The write that keeps a Start as sent also keeps on its run the latest end of a key its stock held as read in
  that pass, where it is later than the one kept, and `getProjectWork` answers it as the run's `lastReleaseEnd`. While a plan is
  held or its offer waits for its lane, the pass reads the plan's stock too, at most once a minute and only until each
  of its runs keeps an end, so a release that ran out unused still reads as one; one that ran out before any pass read
  it does not. A Start
  Porelo refuses owes the take back; one it keeps waiting longer than one polling period owes it back, and an offer
  whose stock is empty, as before the window certified its keys, takes nothing and sends no Start until it holds one.
  An offer for which Porelo counts keys left, but none whose release names its repository, or the whole project for a
  task that reads every repository, takes nothing at all: it waits under NOT_RELEASED, asks the person after one
  polling period as a missing key does, and starts at the next pass once a key that fits is there, while the other
  offers go on. A key without a release fits every repository, and a stock Porelo did not count fits as well, so a
  Porelo whose keys name no release starts as before. A Start refused as `NotReleased` waits the same way, and takes
  nothing again while its stock reads as it did before; the rework of a standing task waits alike once its Start found
  no key or none released. A take holds an issue only as long as the issue did not move again since: the take keeps
  when the issue entered its working state, where the store tells it, so after a person's move back and a later take by
  another planner, the first take neither starts, nor counts the issue as its own, nor gives it back; the person is
  asked instead. A store that tells no such time leaves the take unmarked, and the take holds the issue by its state
  alone. Where the person starts an issue again whose task failed or was stopped, the new run keeps the earlier take
  while it still holds the issue, so the new task starts on it. A board read with faults that lacks an issue of a take
  keeps the take waiting, or owed. A Start Porelo answers with a wait made no task, so the record keeps it as not sent.
  After a restart, a take whose Start was not sent is started; one whose Start was sent goes on where Porelo finds the
  task by the offer's key, asks the person where Porelo knows none (`StartUnknown`), and waits while Porelo's answer
  cannot be read. On a Git store the push makes a take atomic, so two planners never both start one issue; GitHub
  checks a write against the version read just before it, so two planners whose takes fall within about a second of
  each other can both take one.
- **A start never waits for another task's run to end.** The planner reads the replies to a new task's Start until
  Porelo says that its agent started, and the run goes on without it. Porelo may still refuse a run after that, so of
  a task that runs again the start is answered once Porelo's records say that it runs, asked once a second times
  `polling`, or by the last reply. How a run ends is read from Porelo's records alone. Until the planner's own record
  names a task just started, for at most three minutes times `polling`, no other group of its plan starts, since the
  plan's placements do not count that task yet, and the planner does not start itself anew.
- **What protection a task has is Porelo's word alone.** The planner reads from Porelo's record of each task whether it
  counts as weaker, its runtime and what it lacks, and passes them on in Porelo's words with the plan's groups, the
  tasks of a run, the agents of an analysis and each time a plan's deputy ran. It works out nothing of it and refuses
  nothing for it. They are never kept in the planner's own record: after a restart they are read again, and until then,
  as for a record that does not say it, they are left out, which reads as weaker and never as protected. A record
  belongs to the start whose key it names, so what was read holds for that start: a new one in the same task is unknown
  until its own record says it, and the plan shows a task with its last start. A task at work is read again each time,
  since one that goes on after a restart of the machine can have another runtime; an ended one is read once. The screen
  marks each weaker or unknown task with one sign and its words: in the chart, at the lower left corner of its group's
  bar.
- **A used key is no running task.** Where Porelo refuses a start since its key is used, Porelo's records and list
  decide. A run by that key counts as started, and a start that may still be under way is asked again. Otherwise an
  earlier try of the start failed: the stopped container it left holds the branch of the pull request, so the planner
  removes it, without force and only where Porelo shows that it never ran. The offer ends, and the person is asked,
  with what was not removed and why; their next start has a new key and goes on in the same open pull request.
- **The plan says why it starts nothing** in the board's `planHeld`, with `placedAt`, when its placements were read:
  STARTS_HELD with each hold of the account's starts Porelo lists (an answer Porelo did not give is never read as
  none, and a refusal for holds none of which can be read names one hold of the kind `unreadable`), VAULT_LOCKED
  (the placements rest on the last read), USAGE_REACHED, RECORDS_UNREAD and FUNCTION_NOT_OFFERED, which
  names every function missing, that of a rework starting anew among them, and stands too while orders a stop cut off
  wait for one, but not while they wait for a store or a record out of reach. RECORDS_UNREAD stands until the planner's
  Watch of Porelo's task records has had its first answer from porelod, so the plan starts nothing it cannot yet see
  running; a planner in mock mode reads none and takes them as read. USAGE_REACHED is
  read at each pass from the same answer of porelod's List as the holds: it stands while `usageReached`
  names a limit and names each agent with its provider and, where Porelo gives one, the time the limit ends; it keeps
  only the group offers that start a limited agent, or that name no agent, while other agents' offers start. An answer
  without `usageReached`, one in another form, an entry without its agent or provider or no answer at all is never
  read as none: USAGE_REACHED then keeps every agent. A change of
  it on porelod's Watch wakes every followed plan, whose next pass reads them afresh, so a plan goes on by
  itself once a limit ends; the planner never ends a limit itself when its time passes, porelod's next answer does.
  In mock mode neither stands. A [deputy](#a-plans-deputy) that does not run is none of these reasons. Porelo's restart
  hold is a reason of STARTS_HELD like every other hold, which the person lifts; while it stands alone, the task of a
  Start sent before the planner's own restart is still looked for, and one not found is judged only after the lift.
  STARTS_HELD and VAULT_LOCKED keep every offer, as Porelo or the vault refuse its Start anyway; FUNCTION_NOT_OFFERED
  keeps each offer whose own start needs the function, a pressed one included; RECORDS_UNREAD and USAGE_REACHED keep
  only the offers of the plan's groups, never one the person pressed for or one of no group. A plan that cannot be read,
  as its files or the computer's installation cannot be, starts nothing while that lasts, a pressed offer included: each
  offer of it waits as NOT_PLACED, whose words say so, and is asked again at a later pass, while the project's other
  plans and the offers of no plan go on. After each pass with a running plan the reasons that stand are written to the
  plan, outside the pass's locks, and only what differs from those the plan holds becomes a PLAN_HELD or PLAN_RESUMED
  event of the planner, written once against the plan as it stands: a reason a stopped planner left behind ends at the
  first pass after its restart, and a new plan takes the reasons that stand. A write that fails is logged with its cause
  and keeps no offer back. The plan goes on by itself at the next pass after the reason is gone, a lifted hold being one
  that Porelo's Watch tells. An offer held back for a reason is kept and asks nobody.
- **A plan starts nothing past its own usage bound**: before each pass the planner reads Porelo's task records once for
  every running plan of the project, from the first of them on, and sums for each plan the tokens of its own tasks,
  running ones and its deputies and assistants included, against the plan's total and against each model's bound, by the
  model's name as Porelo records it. Once the total is reached the plan starts nothing more, a reading or a rework included; once a model's bound is
  reached, no task of that model and none whose model is its agent's own. An offer of the plan the person pressed for
  waits too, with the same reason, and one of no plan starts. A Start sent before and not answered is not sent again;
  its task is looked for by its key, and the person is asked where Porelo knows none after one polling period. Tasks at
  work go on, and the project's other plans are untouched. A request Porelo has no count of, as one that broke off, is
  taken as the average counted request of the same tasks, rounded up. A sum that is not known (Porelo does not answer,
  none of the requests made was counted, a task without a record, a plan's log that dropped events since the plan's
  start before this run of the planner read them; for a model's bound, also a task of no named model) counts as
  reached, and is asked for again every few seconds until it is known, with no offer waiting too. A kind of token the
  agent's format does not report is no missing one, and reasoning is counted within the output. A task of a run that a
  later order replaced
  still counts, as the plan's log, or the work record while it still carries the event, names its start; a rework that
  went on in a task of an earlier run or plan is named there by that task, whose one record holds the tokens of all its
  runs. A task that a run carries over from a run of another plan, or of none, counts neither as this plan's nor as one
  without a record.
  Each offer held back names PLAN_USAGE_REACHED, the plan takes the reason with one USAGE_REACHED event that names the
  bound, and `getProjectWork` answers one item of the plan in `plansOverBound` with each bound reached and the tokens
  used, which counts among what asks the person. Raising the bound with `setPlanInputs` lets the plan go on at the next
  pass. It also lets a plan go on whose tasks' model refused every request: a task started before the person last set a
  usage bound, and not run again since, of whose requests none was counted, counts as none used. One started or run
  again after it holds the plan as before until a request of it is counted; ending the plan takes the item away.
- **Each recompute names what moved, and time passing alone moves nothing**: a group not started shifts with the time
  and keeps its place, order, reason and length by the minute, so it is not placed again; a group whose order,
  reason, start now, or length changed is, as is a group at work past its estimate. A story has two ends, by its
  estimates and with every issue at its 80th percentile (the estimate times the 80th percentile over the median of
  the issue's size and repository, absent where an estimated issue of the story is not measured). When a recompute
  placed any group again, each story whose ends moved by a minute or more gets a PLACED event, ENDS_MOVED, that names
  its baseline, its minutes against it and, in `movedBy`, the revision of the event of the same write that moved it;
  a write with no event of its own names none. The velocity is computed from the minutes the finished issues hold, on
  the very board the plan is placed on, and asks nothing of porelod. A story's 80th percentile end that appears or goes
  is written by the next recompute though no group moved; one that only changed its value waits for the next movement.
- **Once a run of a task ended, its issues get what it took**, whoever started the task: minutes, new tokens and one
  stage, as [github-issues.md](github-issues.md#what-a-run-took) describes. The planner reads the ended runs from
  Porelo's records after each look at its tasks. A task that names no issue, such as an analysis's agent, adds nothing.
  A project it never read before is read one day back, so work that ended earlier is not added afterwards.
- **A plan freezes the throughput it starts with**: ordinary plans of the current duration model supply one sample
  for each story or issue of no story whose first planned end and first reached review time are known. A sample is
  the reached span divided by the planned span, both counted from joining, times the factor that plan used. Null,
  zero and negative spans supply none. With at least three usable samples, the median is clamped to 0.1 through 10;
  before that the factor is 1 and the source is NONE. MEASURED names the sample and distinct plan counts. The factor
  multiplies each whole estimate and its p80 before placement; a remaining figure the person set stays as given.
  A running plan keeps its factor when another plan ends. A draft's picture and release read the calibration then
  available. Calibration changes alone write no event; PLAN_STARTED carries the calibration it freezes.
- **The first promise and first review time stay**: the first end by estimates after joining is frozen even when it
  differs from the plan bound by less than a minute or no group moved. Once every issue of a story or issue of no
  story stands in review or later or is closed, the plan writes REVIEW_REACHED once for that owner. Rework leaves
  that time intact. The API answers planned, reached and offBy, the reached end minus the planned end in minutes,
  positive when late and null unless both ends are known. Calibration and offBy are not drawn in the plan picture.
- **Finished results outlive the plans they measure**: `plan-results.jsonl` lies beside the project's `plans/`
  directory, never in it. The result holds the plan's start, end, reason, duration model, frozen factor and kind,
  plus each owner's joined, planned and reached times and joining estimate. Every ending except DRAFT_DELETED
  keeps a result keyed by plan id under the work record's project lock. Open keeps a missing result again, so a
  crash after the forced ending loses none and doubles none. Atomic replacement keeps the latest 50 results by
  ending time, then id for a tie; replaying older plans cannot displace newer ones. Every line is validated, and a
  damaged line refuses each use of the file (a start, a draft's picture, an ending's result), never the work record
  itself. A PLAN_STARTED change carrying analysisOf marks temporary analysis, which supplies no
  sample; results of another duration model supply none either. A snapshot without measurement fields reads as
  factor 1, source NONE, with no analysis marker or first planned end.
- **The person sets the plan's inputs** (`PATCH /projects/{project}/plans/{plan}/inputs` with the revision seen): the
  order of the stories, sub-agents per lane (at most what the lane's agent found sensible in the plan's analysis, and
  never more than 4; more is refused naming the lane and its most, for a preview and a variant too), the WIP limit, the end, the usage bound and per story what the
  assistant may add. The change is one INPUT_CHANGED event of the person's, committed on its own under the record's
  lock, and the groups are then placed anew; nothing is written on the board, whose priorities stay. A task's signed
  call is refused, as for every operation of the person's. An end more than 168 hours after now is refused as
  InvalidSettings, also for a plan the project does not hold, and the same holds for a preview and a variant; the end
  the plan has already is no change and is not judged, so a plan stored with a later one goes on.
- **A plan's assistant changes one input at a time** (`POST /projects/{project}/plans/{plan}/inputs`), as a task of the
  plan whose role holds the right `plan`; the person's socket answers not found. It names the change, a reason of one
  line and the revision of the plan it saw. The change is one INPUT_CHANGED event with the task as its maker, written
  together with the placements it gives, and nothing is written on the tracker. `getPlan` answers in `inputs` what is in
  force in a running plan.
  - **What is left of an issue** (1 to 100,000 minutes) counts in place of its estimate. It runs down while the issue is
    at work, from when it was set or, if later, from the issue's start; for an issue that waits it stays whole, and one
    used up is taken to end now.
  - **A blocker of the plan alone** holds the issue back beside its blockers on the tracker. Both issues have to be in
    the plan. One the issue has already changes nothing, and one that makes issues wait for each other in a circle is
    refused; the tracker's blockers, the plan's and those a run still waits for count for it.
    A task that waits to start waits for a blocker added to any one of its issues, unless it works the blocker itself.
  - **The sub-agents of a lane** go at most as high as the person set them, which is none where the person set none.
  - **The WIP limit** goes at most as high as the person's; where the person set none, any may be set. A change without
    a count lifts it, and the person's stands again, or none.
  - **What the person sets afterwards** is in force in place of the assistant's.
  - **What stands against a change**: a plan held, past a usage bound of its own or ended (PlanNotRunning), one not yet
    looked at since the planner's start (Busy), an input, a bound, the scope or the plan's state changed since the
    revision seen (PlanChanged), an issue the plan does not hold (NotInPlan), and more than the person set
    (BoundReached, which names the most). Placements, tasks and issues that moved on since do not count.
  - **The same call sent again** by the same task answers what the first one did, after a restart too, and is judged by
    nothing anew. The answer names the revision of the change itself.
- **A plan's assistant splits a story of its plan into new issues** (`POST
  /projects/{project}/plans/{plan}/stories/{story}/split`), as a task alone, with 1 to 100 issues, a reason of one line
  and the revision seen.
  - **The person's bound of the story limits it**, in issues and minutes. What is used is summed from the splits' own
    events and stands in `getPlan` beside the bound; a new bound keeps it, and the person's own issues never count. A
    split past the bound, or of a story without one, is refused (BoundReached) before anything is made.
  - **It is noted in the work record first**, with the id each issue's save gets. Each issue is then made by a save of
    its own, as `createIssue` makes one without a priority, a worker or labels, in the workflow's Backlog state; where
    the tracker makes no issue in a state, a second save moves it there. An issue `createIssue` would refuse is refused
    alone, and the others stand. So is one in the project's own repository where the project names others, since no task
    works there.
  - **What a stop or a lost answer left goes on** at the planner's start and at each pass over the project's plans. The
    planner asks its queue by the ids: a save that was written gives its issue, one the queue never took is made now,
    and one still under way or held for the person leaves its issue open. Where the queue cannot tell, the issue is
    looked for on the board. A held save the person drops makes no issue.
  - **It ends once each issue is known**: one ISSUE_CREATED event for each issue made, all in one write, with the task
    as the maker, and only then the plan takes the issues. A plan that ended meanwhile still gets the events and the
    count; the issues stay in Backlog outside it.
  - **One split of a plan at a time.** Another one is refused as Busy while the first is open. The same call of the
    same task answers what is known by then, after a restart too.
- **A caller previews the plan under given inputs** (`POST /projects/{project}/plans/{plan}/preview` with the revision
  seen): the same inputs as `PATCH .../inputs`, and a further story of the board weighed as joined. The plan as it runs
  and the plan with the inputs are each placed anew over a copy at one time, with the same scheduler and the same
  folding of PLACED events as setting the inputs, so the preview's placements are those setting the inputs would give;
  it answers each story's ends, the critical path and the groups whose lane, start or end differs between the two.
  Nothing is written: no event, no revision, no board, no lock of the work record, and no window is told. A task's
  signed call is answered too, since only setting the inputs is the person's. A stale revision is refused as
  PlanChanged.
- **The person keeps variants of a running plan** (`GET`, `PUT` and `DELETE /projects/{project}/plans/{plan}/variants`):
  inputs under a name, at most 10 for a plan and each at most 64 KiB as the plan's file writes it. A variant holds every
  input it stands for, each story's two ends as a preview of those inputs gives them, and the estimates and the
  calibration they were computed with, all from one read. It is no plan: nothing of it is placed, started or shown on the board, and keeping, replacing or removing
  one makes no event and moves no revision. Keeping the same inputs under the same name at the same revision answers the
  variant kept before. Whether the plan still runs, its revision, the count and the size are judged under the record's
  lock, so a variant that meets the plan's end is refused. An ended plan has none, and no plan reads another's. Keeping
  and removing are the person's; a task may read the variants, paged by name.
- **Taking a variant over makes its inputs the plan's** (`POST .../variants/take` with the revision seen), as one
  INPUT_CHANGED event of the person's that names the variant in `variant` and holds only the members that differ from
  the plan's; the groups are then placed anew, as when the person sets the inputs. Issues, stories and lanes the plan no
  longer has are left out, and an issue the variant does not name follows the named ones in the plan's present order.
  What the person set for a story that was not in the plan when the variant was kept stays; for a story it knew, a bound
  it does not have is taken away. A variant does not tell which lanes it knew, so a lane it does not name keeps the
  sub-agents the person set for it. A variant without a WIP limit leaves the plan's present one as it is, as a preview of its inputs
  does, since the inputs have no word for none; the window's question before the take-over says so. An end and a usage
  bound every variant has, as every running plan does. Only what then differs from the plan is told as a change. A
  preview of a variant's inputs weighs them alone, so its ends can differ from the plan's after the take-over where
  something was set for a story, an issue or a lane the variant does not name. A variant whose end has passed is
  refused, since it would end the plan, and so are one whose end is more than 168 hours after now and inputs longer
  than one event may be; nothing is written then.
- **The person names the plan** (`PUT /projects/{project}/plans/{plan}/name` with the revision seen): 1 to 120 code
  points without a control character, a line or paragraph separator or an unpaired surrogate, blanks at its ends taken
  off. The rename is one PLAN_RENAMED event of the person's in the plan's log; it places nothing anew, reads no board
  and tells no window, and getPlan answers the name from then on. A plan file written before names were kept loads
  without one, and the window then shows `Plan <id>`. A task's signed call is refused, and MCP does not offer it.
- **`GET /projects/{project}/plans`** lists the project's plans in the order they started, each with its id, its name
  where it has one, its state, when it started and, once ended, when it ended; the end's time is read from the plan's
  log. A project that never had a plan lists none.
- **`GET /projects/{project}/plans/{plan}`** answers the plan as last computed and never waits for a writer; with
  `placements=true` it names the placements too, and for a running plan `done`, its work that is done. The board names the newest running plan's id in `plan`; a person who
  never looks at the plan sees the board as before.
- **Done work stays in its running plan.** When the work of a task landed, the plan's log keeps with that event each
  issue it built, its repository, and when the task started and ended; `done` answers one bar for each issue and task,
  so a build and its rework are two, and a reading none. A push that was forwarded to the task's own pull request is
  done once the planner reads that the pull request merged while the work waits there; where no work waits there, as a
  reader reads it on its branch, it is done with the landing of its push. The groups at work keep their
  rows, and each done bar takes the first row of its lane that is free over its time. Work that landed before the
  planner kept this has no bar.
- **`GET /projects/{project}/plans/{plan}/events?since=<revision>`** answers the events from a revision on in pages
  under 60,000 JSON characters, `next` naming where the following page starts; an event larger than that, such as the
  change of a large draft, is a page of its own, whole. A revision below the oldest the log keeps answers RevisionGone
  with that oldest, also for a later page whose start was dropped after the page before; never an empty page. A task's
  signed call is answered too.
- **`GET /projects/{project}/plans/{plan}/report`** answers what happened under one plan, running or ended, for a person
  who was away: its events in groups - left for the person, a task stopped, a decision, work at the gate, work landed,
  an issue created, a forecast moved, usage, the planner away - and leaves out the rest, such as each new placement. A
  move the planner made by a work rule is a decision, with that rule and the states from and to. An attention, a
  refused order or a hold is left for the person only while no later event of the plan, one after the page too, ended
  it; the plan's end ends every hold.
  A forecast that moved names the event that moved it, a stopped task the attention it raised.
  - Without `since` the person's report starts after the revision they marked as read, a task's at the plan's start. A
    start the log keeps no more answers RevisionGone with the oldest kept revision.
  - Pages are under 60,000 JSON characters, each at least one whole entry; the last also names the tokens the plan's
    tasks used and each story's ends, and where these do not fit beside its entries, the last entries follow with them
    on a further page.
- **`GET /projects/{project}/plans/{plan}/watch`** answers what stands still in one running plan, computed at each call:
  its tasks at work without the plan's deputy, each with the last sign of its work, and the findings. It changes
  nothing. An ended plan answers empty lists. The person reads any plan's, a task its own plan's alone.
  - **`STALLED`**: a task showed no sign of work for longer than its issues' estimates together times the factor of the
    work rules. A sign is its start, its last report, a change of its held or landed items, or the end of a wait. No
    task is stalled while it waits for the person or for Porelo: with an item held or at the gate, a question, a host
    restart it has not come back from, or its agent's usage limit. Nor is one whose report cannot be read, nor one with
    an issue without an estimate, which says so in `noEstimate`.
  - **Silence is counted only while the planner sees Porelo's tasks.** Its own start begins the count anew, and so does
    a gap of more than two minutes: a suspend, a jump of the clock or a lost connection to porelod.
  - **`ROUNDS_EXCEEDED`**: an issue stopped with all its reading rounds used up; one stopped in an earlier round is
    none.
  - **`STARTS_REFUSED`**: a start of an issue was refused once more than the retries the work rules give the plan's
    deputy. Each try counts once in the work record, however often its refusal is read, and a start that succeeds
    clears the count.
- **`POST /projects/{project}/plans/{plan}/tasks/{task}/report`** takes the report of a plan's deputy on a task of its
  plan: the finding `STALLED`, `ROUNDS_EXCEEDED` or `RULE_BROKEN`, a reason of one line and the task's mark as the watch
  showed it. Only a task whose role holds `decide` in that plan calls it; the person's socket answers not found.
  - **The planner confirms the report before it acts.** `STALLED` and `ROUNDS_EXCEEDED` must stand in the watch read at
    the call, and `RULE_BROKEN` must name a work rule that exists; what the task did against it, the planner cannot
    check. One not confirmed is refused as ReportNotConfirmed, and the log says what the watch saw instead. A task that
    moved on since is refused as ItemMoved, and one of another plan, or a deputy's own, is refused too.
  - **A confirmed report stops the task** and its issue asks the person with STOPPED_ON_REPORT, which the deputy cannot
    answer. The plan runs on. The stop is noted before Porelo is asked for it, so a restart takes it up again.
    While that stop is still open, one a person makes in Porelo itself is told as the report's.
    Where Porelo's answer to the stop is lost and a person lets the task go on before the planner's next pass, that
    pass stops it once more, since Porelo names no time of such a going on.
  - **Past `watch.stopsPerHour`** the task keeps running and its issue asks the person, with the outcome PERSON_ASKED,
    until the task ends: what its end says then stands in place of the report.
  - The same report sent again answers what the first one did and stops nothing more. The issue's work keeps the finding,
    what was measured, its bound and the reason in `reported`, after a restart too.
- **`PUT /projects/{project}/plans/{plan}/report/read`** marks the report as read up to a revision. The mark stands in
  the plan's file, only moves forward, and is no event, so the plan's revision stays; a revision above the plan's is
  refused as InvalidInput. A task's signed call is refused.
- **`GET /plans`** (listPlans) answers every plan of every project the planner plans, running, drafted or ended,
  each summed up: its project, stories with their titles, issues and how many of them are built, bounds, start, end
  and why it ended, the share of its time used, and `needsYou`, the project's items asking the person whose issue
  its scope holds; a draft names its open checks as codes and words. Two running plans of one project stand side by
  side. A running plan that reached a usage bound of its own counts as one more in `needsYou`, and so does a running plan
  whose issues wait for a key, once. The tokens a plan used,
  which `getPlan` answers too, are the sum of Porelo's task records of every offer of its runs, of those its log
  names as started, and of its deputies and assistants, matched by the plan
  each run belongs to, cache reads included; a request without a count is taken as an average one; the figure is
  absent, never 0, where none of the requests made was counted, where a task of the plan ran and no record names it,
  where the plan's log no longer tells every task it started, where Porelo does not answer, where a story of the plan
  was run again in another plan, or where the work record no longer holds a run of the plan. Titles, the built count
  and checks come from the board the store holds, absent while it holds
  none, so the list never waits for a board.
  Without the Matrix homeserver it answers `PlansNeedHomeserver` naming no project. It is offered to the
  person's MCP and never to a task: as its path names no project, a task's certificate could not be held to one, so
  a task's signed call answers `NotForAgents` before its signature is judged.
- **`GET /plans/events`** streams, as Server-Sent Events, that the list of plans changed, for the window, and is never
  offered to a task or the MCP. Each event `plans` carries the number of the last change as its id and as
  `{"number": n}`, and no plan: one comes first on each connection, then one after each plan event the work record
  wrote in any project, whether a window follows that project or not. Changes within about 300 ms are told as one
  event; a comment line `: keep-alive` keeps a quiet line open as on the board's stream. The record tells it after the
  event is written, outside its locks. Without the homeserver it is refused as listPlans is, before the stream starts.
  The window follows it for each machine whose plans it read once, and reads the list on each event, the first of each
  connection included, so the Plans page and the number beside Plans show a change made elsewhere; a stream that
  breaks is opened again after a doubling wait, and one refused as the caller's (`PlansNeedHomeserver`,
  `NotForAgents`, a planner without the stream) is asked for again only after a read of the list succeeds. A value
  that changes with no plan event, such as the tokens a plan used or a running plan whose end passed, stays as last
  read.
- **The window compares a running plan's variants on a page of its own**, opened from the line above the plan's picture
  and kept as a place of the Plans pages, so a restart returns to it with its plan. It reads every page of the variants
  and shows each story's two ends, first in the plan as it runs and then in each variant, a story only a variant still
  has by its id. A story without an estimate is said to have none, since the planner answers the plan's end for it; a
  kept end is judged by the estimates and the end its variant was kept with, not by those the plan has now. Opening a
  variant asks for a preview of its inputs, without the issues, lanes and stories the plan no longer has, since a preview
  refuses those, and shows those ends beside the kept ones; the kept ones never change. Each read of the plan asks for
  the preview anew, and one refused since the plan changed reads the plan and asks once more. Keeping sends the revision
  the page showed when the person pressed, so no input they did not see is kept. Taking over, removing and
  keeping under a taken name ask the person once, and each is followed by a read of the plan and its variants, after a
  refusal too, whose words the page shows; for a plan that changed meanwhile it says so itself, and a second press is
  judged at the revision then shown. The page of an ended plan says that its variants went with it.
- **The query views `plan`, `placements` and `planEvents`** answer the same figures as `getPlan` and the events the
  log keeps, to a caller who sees the runs; a task's offer that made an event only on a run the caller owns.

### A plan's deputy

Where the work rules name a role with the right `decide`, a running plan can have a task of its own of that role, its
deputy, which reads the plan's watch and answers what is a deputy's to answer. It has one while the person switched it
on, and is off until then. Without such a role no deputy starts, and what needs a person waits for the person.

- **The person switches it** at the plan's release (`deputy` of the release) or later
  (`PUT /projects/{project}/plans/{plan}/deputy` with `on`), for each plan by itself and never by a task. Both are
  refused as InvalidSettings where the work rules name no role of a deputy, and the later one as NoPlan for a plan that
  does not run. A release writes the start and the switch in one write, with one event each. The same value again
  writes nothing. The switch keeps its value while the work rules name no such role, and no deputy runs then.
- **The plan never waits for it.** Its groups start whether the deputy runs or not.
- **Switched off, it has no rights from that write on.** An answer is taken before it or refused. Its task is stopped at
  once; until it is gone, each of its calls on the plan's work is refused as NotThisPlan and every other write as
  OperationNotGranted. Switched on again, a new one starts as soon as the old task is gone, without waiting for the
  interval. One whose start Porelo has not answered yet gets no rights back either: its task is stopped once it is
  known, no new one starts before that, and `why` says so.
- **The plan's answer says how it stands**: OFF, STARTING, RUNNING, or NOT_RUNNING with `why`, a sentence for the
  person. The windows are told through `GET /plans/events` when that changes, without an event of the plan.
- **It starts only with its operations released.** The planner asks Porelo before a plan is released, which it refuses
  naming what the project does not release, whether the deputy is switched on or not, and again before each start of a
  deputy, where `why` names it.
  The start names exactly the tools of the role, and none goes to a Porelo that does not judge tools.
- **It takes no place of the plan's work**: no lane, no place in progress, no repository and no workspace. Its start
  names the agent and the model the work rules' `deputy` names; without them Porelo takes the one agent signed in, and
  refuses the start where several are. `why` and the log then give its words.
- **It lives while its task stands and its last call is no older than two intervals** (`deputy.interval` of the work
  rules, 10 minutes unless they say otherwise). Any call of its task to an operation of the plan counts, found by the
  key its start was given and never by its name.
- **A silent deputy is stopped and replaced.** Its rights end with the stop the planner asks for, and a new one starts
  only once Porelo says that the old task is gone, so two never run for one plan. The plan's event of the stop names the
  planner as its maker and the silence as its reason. Silence counts only in time the planner saw Porelo's tasks without
  a gap, so its own restart, a suspend or a jump of the clock begins it anew. While a new deputy could not start, as
  with a hold on starts, a locked vault, the usage limit of its own agent or no key, a silent one is left running.
- **A deputy starts at most once an interval**, whatever ended the one before. One whose certificate ends is replaced
  one interval earlier. One a restart of this computer took down is waited for where a person can let it go on, and
  `why` says so; one that cannot come back counts as ended.
- **Its key stands in the work record before its start is sent.** A planner that stops in between finds the task by the
  key and starts no second one, and a start without an answer is sent again only under the same key.
- **It draws from the plan's own stock**, by a key released for the project's own repository. A release and the plan's
  stock count one key for each four hours the plan runs and one for the deputy that takes the last one's place an
  interval before the plan's end, whether it is switched on or not. While it is on, the last key that fits the deputy is kept for it
  before any group. A start the person presses may take that last key. Without one `why` asks for keys and nothing is
  sent. The first keys are certified only after the release, and nobody tells the planner how that goes. So for one
  polling period (`planner.poll-interval`) after it, while no task of the plan drew a key yet, the deputy counts as
  starting.
- **It counts against the plan's usage bound**, one that was replaced included, since its key names its plan. At a
  reached bound no new one starts, neither the first nor a replacement, and `why` says so; one at work goes
  on, a silent one too. Raising the bound lets a new one start. None starts before the planner read the plan's usage,
  which it does without waiting for the deputy. Where a model has a bound of its own, a deputy the work rules name no
  model for leaves that bound's sum unknown, which counts as reached.
- **The end of the plan or of its role in the work rules stops it**, also after a restart of the planner. Work rules
  that cannot be read change nothing for a plan that runs. One already told to end is stopped all the same. While work
  rules with a fault name no deputy role, a plan whose deputy is switched on still keeps the last key for it.
- **The deputies of one project's plans are looked after one after the other.** A deputy's start that builds an image
  delays the checks of the project's other plans until Porelo answers it; other projects go on, and an assistant's start
  delays no deputy.
- **The work record keeps when it was switched, when it ran and what it did**, each answer and report with its time and
  issue, and one plan's answer names them as `deputy`; a list of plans does not. A project keeps at most 4000 such
  switches, times and acts over all its plans and then drops the oldest, so the record can always be written; whether a
  deputy is on is kept apart. In a record written before the switch each deputy is off.

### A plan's assistant

Where the work rules name a role with the right `plan`, each running plan has one more task of its own of that role,
its assistant, which watches the plan for the persons in its chat and answers them. The planner keeps it as it keeps
the [deputy](#a-plans-deputy), under the same rules for its key, its replacement, its certificate and its end, and with
these differences:

- **No plan waits for it.** What keeps an assistant from starting stands in the planner's log and is no reason of the
  plan; a stock still waiting for its first keys is not logged. It takes no lane and no place in progress.
- **It is never switched and waits for no deputy.** Each running plan has one, whether its deputy runs or not.
- **It takes no key the plan needs.** It starts only while the plan's stock holds more keys that fit it than the plan's
  open work and its deputy, where that is switched on, still want, the readings and reworks its rounds still allow
  among them, in each of their repositories, and never before each story of the plan was ordered. A release and the
  plan's stock count its starts as they count the deputy's.
- **It counts against the plan's usage bound**, one that was replaced included, since its key names its plan. At a
  reached bound, and before the planner read the plan's usage, none starts, and one that runs goes on.
- **It lives while it calls.** Any certified call below its plan counts, a read of the plan, its events, its report or
  its variants and a preview among them. It calls every 10 minutes at the latest; one silent for two such intervals is
  stopped and replaced, which the plan's events tell with the reason ASSISTANT_SILENT.
- **It writes nothing but what needs its right.** Every other write of a task that was started as an assistant is
  refused as OperationNotGranted before anything is judged, also while it is stopped, once it was replaced and after its
  end. Porelo's list tells which task calls. It is asked for a write alone, and only in a project whose work record
  names an assistant. A task the list does not name is refused too, and while the list cannot be read each such write is
  refused as TasksUnreadable.

## The analysis of stories

The person asks for an analysis of one or more stories; agents read their issues, each hands back a result file, and
the person answers each point before the analysis is accepted and written to the board.

- **Made, then started.** `makeAnalysis` takes the stories and the versions the person saw, refuses a story changed
  since (`AnalysisChanged`), and answers the analysis's id, its agents and the release of its key stock
  `planner/analysis/<id>`; it starts nothing. `startAnalysis` starts the agents: one lane per repository group of the
  stories' issues, which reads its repository alone, and each reviewer of the work rules, which reads every repository.
  No task works in the project's own repository, where its settings live: an issue there gets no lane of its own where a
  reviewer reads it, and a lane that holds it reads every repository. A story with no issue left is not analyzed:
  `makeAnalysis` refuses it and names it, as its pre-analysis finds its first issues. Each agent is a Porelo task in
  mode AGENT whose attended session starts at once, detached, with its prompt as the first turn, drawing a key of that
  stock, in the analysis's chat `analysis-<id>`. While the stock's keys left cannot be drawn one by each agent to start,
  a start, Extend or Analyze again is refused as `AnalysisKeysNotReleased` with the release to make, and nothing starts:
  a key whose release names repositories fits only a lane of one of them, and a reviewer or a lane of several
  repositories only a key released for the whole project. The release's `tasksWanted` is the number of unused keys the
  stock is to hold, one for each agent to start now, those it holds already included, and its `until` the end a start
  now gives, now and the work rules' hours (Extend's own hours for an extension), which the keys are kept within;
  `getAnalysis` shows the analysis's own end beside it. A start Porelo itself refuses, such as for an agent that is not
  signed in, is answered `AnalysisStartRefused` with Porelo's name for it, its parameters and its words;
  `PoreloUnreachable` stays for a Porelo that gave no answer.
- **What the agents estimate on.** Each agent's file `stories.md` holds, beside the stories and their issues, what the
  project's finished issues took, from the same one read of the board: for each repository of these issues and each size
  the median and the 80th percentile of the minutes and of the new tokens, from how many issues, and whether they are
  the repository's own figures or the project's, by the rule of the velocity; and for each issue the finished issue of
  its repository that shares the most words with it, with its id, title, size, minutes and new tokens. Where nothing is
  measured the file says so and gives no figure, the minutes `stats/seed.csv` expects included. Costs are given in
  tokens alone.
- **Bounds.** An analysis ends at its end time, by default one hour after its first start, and at its usage bound,
  by default 40,000,000 tokens per issue. The usage is summed from Porelo's task records of its tasks since the first
  start. A poll that cannot read the usage, as while Porelo restarts, leaves the tasks running; the third such poll in
  a row stops them as at the usage bound, and the end time is checked at every poll. The usage then stands below the
  bound, so the window says that it could not be read, as where the model refused every request, and not that the bound
  was reached. Where the usage cannot be read when the agents are started anew, the new bound counts the new tasks and
  those before them that are not stopped yet, and no earlier one. A bound reached stops every task, and
  the next poll stops those Analyze again replaced, so its answer waits for no Stop; one whose Stop failed is stopped again at each poll until it is stopped, also
  after a restart, and is not shown as ended before.
  Each agent's start is recorded with its key before it goes out and with its task once it stands, so an agent of a
  start that failed halfway is stopped and its usage counted; after a restart the planner asks Porelo by the key what
  became of a start it holds no answer of. The person starts again, and the analysis stands as before the broken start.
  `extendAnalysis` gives new hours (1 to 168) and tokens per issue and starts the agents anew in the same chat;
  `analyzeAgain` starts them anew at the current revision. The answer's `hours` is the time bound the analysis runs
  under: the work rules' hours at its start and at Analyze again, the hours entered at Extend.
- **An agent that is gone.** Each poll also reads in Porelo's list which of the agents' tasks are gone, run no more or
  hold an agent that ended. One that ended by itself without a finished result is `ENDED`, `waiting` names it, and the
  analysis stands as `STOPPED`, also while others still work: no answer finishes it, and Analyze again starts every
  agent anew. One that ended after its finished result changes nothing. While Porelo does not answer, no agent is called
  ended.
- **An agent that rests.** One that Porelo lists as resting, while it owes a result to a revision formed since its newest
  one, is asked for it again in its inbox at the third poll in a row that finds it so, and once more three such polls
  later. One that still rests three polls after that is named in `waiting` with what helps, *Analyze again*, until its
  result comes, it works again or a new revision is formed; how the analysis stands does not change by it. One that
  works, has a question open to the person or was stopped is not asked. The count holds for each agent and revision and
  is kept in memory alone, so after a restart of the planner the agent is asked anew. An agent whose rest Porelo cannot
  tell is not asked.
- **Results.** Every 15 seconds, scaled by the planner's limits, the planner takes each running agent's newest result
  through Porelo's `Result`, and Porelo's word where its latest take found no usable file (`missing`, `too-large`,
  `unreadable`). A
  result's points are issue analyses, findings and proposals, beside questions to the person. A question offers two to
  nine choices, or none where it asks for a fact, which the person answers in words. A result says how its agent stands;
  only `DONE`, with every issue analyzed and no question open, is a finished one, and a `DONE` with an open question to
  the person is refused, so an agent hands in a new result after each answer.
- **Keys.** The key a point or a question is answered by carries a short digest of its content, the same after a
  restart. One that a newer result changed has another key and is open again, and its old key is `UNKNOWN_POINT`, but
  for an answered question's, which stays answered, so an answer holds only for what the person was shown.
- **Answers.** Each point is accepted, rejected with a reason, or discussed: a discussion tells the agent the point's
  words; an accepted proposal makes a new revision, whose fixed line `Revision <n> of the analysis, from the planner:`
  every running agent is told, with the changes and the request to hand in its result again with that revision, changed
  or not. `acceptAllAnalysisPoints` accepts every open point. An accepted issue analysis may still
  be rejected until the analysis is accepted, as a finding that blocks may; one its agent left out of a newer result is
  still shown, since the acceptance writes it, and so is every answered question, also one its agent replaced under the
  same id; the key of such a one is told as answered already.
- **What holds the acceptance.** `waiting` names it line by line, and `acceptAnalysis` is refused as `NOT_ACCEPTABLE`
  with the same lines: an agent without a finished result to the current revision, also one that asks without a question
  and so waits in its console, or one whose newest result was refused or could not be used, until a later one is taken;
  an open issue without an analysis; a finding that blocks; an open question to the person or between agents. An issue
  counts as long as the board does not hold it in a closed state, which each poll and the acceptance read; an issue in a
  repository no lane works, and one added to the story or filed since, is waited for by nobody.
- **What nobody analyzes.** `notAnalyzed` names each open issue of the analysis's stories, by the board the planner
  holds, that is not part of the analysis, as one added to a story since, or that lies in a repository no lane works, as
  the project's own where a reviewer reads it, and got no analysis from any agent. It holds no acceptance, gets no plan
  and keeps its state. An issue an accepted proposal of the analysis filed is never named, since the proposal carried its
  text. *Analyze again* gives the new agents the issues of the analysis alone. The page names these
  issues in a box as long as the analysis is open, and *Start work* into an analysis says in its step *Who* which issues
  a person works and which stay behind, with the reason.
- **The acceptance.** The request names in `undecided` each point the person has not decided, and the acceptance takes
  these along; blocking findings are not among them. A key that is none any more, or an undecided point it does not
  name, refuses it with their number. All it writes is judged first, over the board as it would then be, blockers taken
  out before blockers are added, and with the blockers the draft holds: a text, a field or a new issue the board would
  refuse, a new issue in a story a warning holds back, a circle of blockers, also one of the draft's own with the
  board's while no proposal adds any, and two points that set different values for one issue each refuse it with one
  reason that names the issue, why it cannot be taken over and what the person does. The refusal's detail then says that
  nothing was saved and how many points cannot be taken over; `acceptAllAnalysisPoints` judges and refuses alike. An
  answer whose decision would be written into an issue is refused as `TextDated`, naming the question and the line, when
  it is given.
- **One save.** All the acceptance writes is one save, whatever the number of points and issues: the new issues, the
  blockers, and for each issue its sections Plan and To be checked with the decisions as one write and, of an
  estimation, its size and estimate as another, which needs the first. Every other write stands on its own, so one the tracker refuses leaves
  the others standing; the refusal then names the issue, what of it is not saved and why, and what is written already,
  the analysis stays open, no issue moves and the agents run on. `acceptAllAnalysisPoints` writes its proposals as one
  save too and forms one revision of those that stand; the acceptance forms none. The issue analyses among its points
  are judged with them, and the acceptance alone writes them. A revision that a stop left unformed after its changes
  were journaled as accepted is formed at the next start, and the running agents are told then.
- **What a stop leaves.** The journal holds the id of each write before the save goes out and what became of it after:
  saved, refused, held or unknown. The next acceptance, and each poll, first asks the project's queue what became of
  the writes whose end is not journaled, and looks on the board for a new issue the queue cannot tell of; then the
  acceptance writes only what is not there, so no issue is made twice. While nobody can tell, the acceptance is refused
  and says so, and a point of that save cannot be answered otherwise.
- **After the save.** The acceptance is journaled with the issues to move and the tasks to stop; then the issues are
  moved, then the tasks stopped, and the key stock is ended. What a stop or a failure leaves of these the polls finish.
  An agent is told as ended only once its task was stopped, and the event `analysis` goes out for each stop journaled.
  An issue whose analysis the person rejected is not written and not moved on, and one nobody analyzed is not moved on.
  A stock Porelo does not answer for, of an ended analysis too, is ended by the next polls until it answers, after a
  restart of the planner as well, for the 168 hours a key can last.
- **Meanwhile.** Nothing outside is asked while the analysis is held, so `getAnalysis` and the stream answer it as it
  stood before, as `RUNNING` and with `accepting`: the steps the acceptance has work for and the one it is at. Every
  other call of the person on it, a second acceptance too, is refused as `NOT_ACCEPTABLE`; while only points are
  written, before the acceptance, such a call waits for them. The end by the person alone is refused as `NOT_ENDABLE` in
  both. A result handed in meanwhile is taken only if the analysis is not accepted then; a bound that stopped the agents
  just before is recorded all the same. An end asked meanwhile or while the agents are being started, as when the draft
  is deleted or the person ends it at its start, is journaled and ends the analysis right after, also after a restart,
  and that draft's issues are not moved. Two acceptances of a project never write side by side.
- **The person ends one that belongs to no run and no draft.** `endAnalysis` ends an analysis that is `endable`: open,
  made for neither the run of a story, which *Stop work* ends, nor a plan's draft, which ends with its draft, and neither
  being accepted nor being ended. Any other is refused as `NOT_ENDABLE`, and nothing changes. Its agents are stopped and
  its key stock is ended; no issue is written or moved, and a proposal accepted before stays. The page of such an analysis
  has the button *End analysis*, which asks first.
- **An end.** It is journaled before the first Stop, and the agents are stopped while the analysis is not held, so the
  project list waits for none of them; every call that would change the analysis is refused meanwhile, and the polls
  finish an end a stop of the planner cut off.
- **Only the person answers.** `getAnalysis` is offered to a task; every write answers a task `NotForAgents`.
- **The stream.** Event `analysis` carries one analysis as `getAnalysis` answers it: once after the first board for
  each analysis not accepted, then whenever one changes; after each new board the open ones alone are looked at again.
- **The page asks for what is not decided.** *Accept analysis* can be pressed only while the planner's `standing`
  is READY; until then the page says what the planner names in `waiting`, a line it has no words of its own for as the
  planner words it. An agent whose newest result was refused is *Result refused* and shows the faults it was told.
  With points not decided yet a question before the acceptance says how many there are, by kind, and sends those very
  keys on a yes. A point or a question whose key is gone is read anew: what the person was writing there stays at the
  same one of the same agent where it only changed, and is said to be gone, with its words, where there is none or
  several could be meant.
- **An open analysis is one click away.** The window's menu has a row for each open analysis under the *Board* of the
  machine whose planner has it, whatever page is shown, with how it stands beside it; one of a plan's draft stands under
  *Plans* and opens at its plan. The card of each of its stories says the same in a line that opens it, that of the
  oldest where several cover the story, and the terminal of each of its agents under *Work* has a link to it, found by
  the task's project and name on the machine of that planner. *Start work*, *Open analysis* and *Stop work* of a story
  go by the analysis its run waits for, never by one of a plan's draft. How it stands, `standing`, comes from the
  planner alone. An analysis whose journal cannot be read is missing from the menu and from the project list; the
  planner's log names it and why, each time the journal is opened.
  The project list names each project's whole set of open analyses, which the screen takes at every read and after a
  lost stream, so one whose end it missed goes everywhere; the event `analysis` stands over a list read before it, and
  a list that names no set for a project leaves what stands.
- **The page shows how far the acceptance is.** The steps the planner names in `accepting`, each done, at work or to
  come, stand on the page in every window that shows the analysis, and nothing on it can be written meanwhile. An
  accepted analysis names each point it did not take over with its issue and why, or says that every point was. A write
  the board refuses is shown with its issue, its field and the reason.
- **Without the Matrix homeserver**, which carries the chat, and in the mock mode, every analysis path answers
  `AnalysisNeedsChat`.

## The mock mode

`porelo-planner --mock` serves the window's mock board, for the window's planning tests, through the same API and
Server-Sent Events, with no Git and no network. Each project gets its own board in memory; a move saves into it with a
new revision and a change event, one fixed story answers `PartlySaved`, the plan is a fixed made-up one whose name a
rename changes in memory, the list of every plan names it beside four more of the two open projects, drafts and an
ended one among them, their times counted from the read, the issues a draft could take are judged on the board in
memory with no story held by a plan, and `POST /mock/reset` restores every board and the plan's
name and forgets the projects given; the rename and the reset are each told on the plans' stream. Only the option
turns the mode on, and it refuses to start unless its runtime directory is set - `XDG_RUNTIME_DIR`, or the property
`planner.runtime-directory` - and is not the account's own, so the person's window never finds a mock.

## Time limits

Every time limit of the planner is its default times one of the four factors of Porelo's limits line, so a slow
network or machine is met by one setting rather than a new build. Started without a line, as the system's service
starts it, the planner takes the line porelod last gave it, which it keeps in its state directory; a line on the command line comes first, before the mode or work command, and wins:
`porelo-planner --limits services=2.0,machines=1.0,polling=1.0,retries=1.0`.

- **The start never waits for porelod.** With no line kept, with a kept one that is damaged or open to others, which
  the log says, and in the mock mode, every factor is 1.0. At each connection porelod's line is read; one that differs
  from the kept line is kept for the next start, and the log names it.
  `--end-with-input` is no option any more and ends a start with exit code 64. A bad line, the option
  anywhere but first, given twice or written as `--limits=<line>` ends the planner with exit code 64 and
  `--limits: <what is wrong>` before anything starts.
- **`services`**: an answer from a tracker's adapter, a Git host or Porelo; **`machines`**: a git call and a save's wait for the project; **`polling`**: how often a followed project is fetched or asked whether it
  changed; **`retries`**: how often a failed read, write or push is made again, and the pause before each try.
- **The duration properties follow their factor too**:
  `planner.poll-interval` and `planner.tracker.poll-interval` times `polling`; a value of zero or less of these, or of
  the fixed `planner.keep-alive`, is refused at start, in the mock mode too.
- **Porelo's own executable is handed the same line** before its verb, for its credential helper.
- **Protocol values stay fixed**: GitHub's rate-limit window, the window in which a change is taken as the
  planner's own, sizes and counts.

## Where it keeps its files

| What | Where |
|---|---|
| The sockets and their lock | `$XDG_RUNTIME_DIR/porelo-planner/planner.sock`, `tasks.sock`, `planner.lock` |
| The files on their way to or from a tracker, each removed when its call ends | `$XDG_RUNTIME_DIR/porelo-planner/transfers/` |
| Held and queued saves | `$XDG_STATE_HOME/porelo-planner/<project>/outbox.json` |
| The keys callers gave their saves, each with its answer, and the names of those let go | `key-<digest>.json` and `keys-gone.json` beside it |
| The work record, the plan and its events | `$XDG_STATE_HOME/porelo-planner/<project>/` |
| The limits line porelod last gave | `$XDG_STATE_HOME/porelo-planner/limits` |
| How far each project's tasks are accounted for: one line per project, its name and a time | `$XDG_STATE_HOME/porelo-planner/accounted` |
| The time the planner last ran | `$XDG_STATE_HOME/porelo-planner/last-ran` |
| The clones | `$XDG_CACHE_HOME/porelo-planner/<project>/` |
| The log, beside the window's | `$XDG_STATE_HOME/porelo/logs/planner.log` |

- Every base is an absolute path read from the environment; a relative path or `..` is refused. The property `planner.runtime-directory` overrides the base of the sockets, `planner.log.base`
  the base of the log, and `planner.state.base` the base of all the planner's state: the held saves, the work
  record with its plans, the host id, the kept log level, the limits and a local project's chosen directory, so they
  move together.
- **Only the account reads or writes them.**
  - Each directory is the account's own, of mode `0700`, reached through no link.
- **The window's planning screen reaches `planner.sock` only through the window's connection**, which says when the
  planner is out of reach, absent, refused or not proven to be the account's own.

### The plan's files

- **Each plan has a folder of its own, `plans/<plan id>/`, beside the work record**, read at each start; a plan id is 1
  to 64 of `a-z`, `0-9` and `-`. An entry of `plans/` that is no plan's folder makes the work record unavailable,
  naming it. A project's one plan kept beside the work record as `plan.json` and `events-*.jsonl`, from before each
  plan had a folder, is deleted at the start with one line in the log, since nothing is kept compatible with it.
- **`plan.json` holds the plan as its events built it**, with `taken`, the last revision it took, and
  `oldest`, the oldest revision the log keeps, and `readTo`, the revision the person marked as read, once they did; it
  is replaced whole and forced, at most 16 MiB.
- **`plan.json` names the version of its form**, which rises with every change of its members. A file of an older
  version is brought to the current form when the plan is opened, one step per version, and written at once, whole
  beside the old one before it takes its place; where that write fails, the plan is read from memory and its next change
  writes it. A file from before the person's own limits were kept takes the limits in force as the person's. A file of a
  newer version, or one no step brings over, makes its plan unavailable, told once a start with its id, version and
  reason.
- **What the person keeps beside a plan is in `plan.json` alone**, its variants among it: no event tells it. It is
  replaced under the record's lock with every event of the log applied, carried through each later event, and refused
  with the file as it was while the record or the plan cannot be written.
- **`events-<first revision>.jsonl` hold the events**, one JSON line each, starting with its revision, at most 256 KiB;
  only appended, each append forced before anything answers, a new segment begun at 1 MiB with its name forced.
- **A change of a run is committed by the work record** that carries its events as pending: the record's write is
  the commit, then the events are appended and forced, `plan.json` follows, and the next write of the record drops
  them. **A change of the plan alone is committed by its line**, appended and forced under the record's lock.
  Revisions are given under that lock, right before the write.
- **A restart** cuts a half last line back, forces the newest segment, appends what the record holds pending and the
  log does not, and replays the log above `taken` into `plan.json`; then the events of each save the outbox keeps
  due are written, each once. Every crash step and every force is proven by a
  test over a disk that keeps only what was forced.
- **Damage makes the plan unavailable, with the reason, until the next start**: an unreadable line before the end, a
  gap, a log that ends below `taken` or starts above it. A record whose plan is unavailable still writes as long as
  it carries no new event; one that does is refused, so nothing is guessed. A failed append is cut back; the events
  stay pending in the record. When `plan.json` cannot follow, the events are still committed and the plan answers
  the reason until it can.
- **The oldest whole segments go** past 7 days, 10,000 events or 16 MiB, never one above `taken`, never the newest.
- **Neither file names an account**: no path, user id, token, container, machine or task label, so another state
  directory loads them unchanged.

### The analyses' files

- **Each analysis has its log, `analyses/<analysis id>.jsonl`, beside `plans/`**, one event a line, only appended,
  each append forced before anything answers, the file the account's alone. The planner reads every log of a project
  the first time it reaches the project's analyses, and an analysis stands as its events built it. A last line
  without its line break is an append a stop cut short, whose event was never applied: it is left out with a
  warning and cut back. Any other line that cannot be read fails that analysis alone, which every call naming it
  then refuses; the project's other analyses are read as ever.

### The log

- **One line per entry** - time, level, trace and span id, class and words, never a stack trace: the start, each board
  read with the faults it left out, each save, the tasks offered and each task's report, refused calls by their kind, and at DEBUG
  each Git call by its subcommand, duration and scrubbed failure.
- **Every value from a repository, Git or the window** has its control characters replaced and is cut to 200
  characters, so no value starts a line of its own.
- **The level**: the window sets it through `PUT /log/level` - ERROR, WARN, INFO or DEBUG - at once, and the planner
  keeps it in the file `log-level` of its state directory, so it holds from the next start. Where none is kept,
  `logging.level.org.fuin.porelo.planner` sets it, INFO by default. Only the planner's own lines reach the file, at
  every level.
- **Roll-over**: at `planner.log.max-file-size` (10 MB) into `planner.1.log` to `planner.3.log`
  (`planner.log.max-history`); every file is the account's alone.
- **The folders**: `porelo/`, which other parts of Porelo share, may be readable by others but not writable by the
  group or others, except by the account's own private group; `logs/` is the account's alone, and a start refuses one
  that is not, naming it.
- **The file is opened only once the planner holds its one-planner lock.**

### The telemetry

Spans, measures and log lines go to an OpenTelemetry collector over OTLP/HTTP; `doc/decisions.md` says what never
leaves.

| Environment | What happens |
|---|---|
| nothing set | sent to `http://127.0.0.1:4318` once a collector answers there, silent until then |
| `OTEL_EXPORTER_OTLP_ENDPOINT` | sent there from the start; one warning per start when nothing takes it |
| `OTEL_SDK_DISABLED=true` | nothing is sent or looked for |
| `OTEL_SDK_DISABLED=false` | sent from the start, as with an endpoint |

An endpoint is an address with `http` or `https` in small letters, a host and, where it names one, a port from 1 to
65535. One with a user, a query or a fragment, which may hold a key, is refused like any other that cannot be used:
nothing is sent, and one warning says so without repeating it. The adapter is handed an endpoint only where the planner
sends to it; for a refused one it is started switched off.

## How it is built

- **One native executable**, built with GraalVM for any x86-64 CPU and, on arm64, for any ARMv8-A CPU. Its
  parts are libraries compiled into it:
  - `core`, the planning rules in plain Java;
  - `store/api`, the store's interface;
  - `store/git`, the store in Git;
  - `app`, the Spring Boot application serving the REST API.
- **Every class stands on one of four sides**: tracker, the board and its tracker's data with the cache; planner, the
  plans, runs and tasks, which uses the tracker's side like any other caller; neutral, used by both and using only its
  own; and wiring, which puts the parts together at the start. A test holds the direction, with `sides.txt` as the
  assignment and `side-breaches.txt` as the uses still against it, a list that only gets shorter.
- **The OpenAPI description is the contract with the window.**
- **Whether the Build may publish** is read by starting the workflow *Publishing preconditions* by hand: one
  pass or fail line for every secret and variable the publish steps use, for reading, uploading and
  deleting in Artifactory's `porelo-files`.

See the [decisions](decisions.md) for what holds and why.
