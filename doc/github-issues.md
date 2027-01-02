# Stories and issues in GitHub Issues

For what a person does with it, see [Keeping a project in GitHub Issues](github-project.md).

A project whose `planner.yml` names the GitHub adapter's board as its tracker keeps its stories and issues in a GitHub project, which the planner reaches through the installed GitHub adapter. The calls the adapter makes to GitHub are not described here.
What holds for every tracker - its priorities, limits, default labels and name - stands in
[How it works](how-it-works.md#the-planning-repositorys-settings).
This page says where each part of a story and an issue stands there. The workflow and the
[work rules](task-roles.md) stay files in the project's own repository; for a file it does not keep, the planner takes
the workflow or the work rules it carries.

## What stands where

| Porelo | GitHub |
|---|---|
| A story | An issue in the project's own repository of the issue type `Story` |
| A story's issues | Its sub-issues, in their own repositories, in the story's order |
| An issue in a second story | Listed under *Also needs* in that story's body; GitHub allows one parent |
| A Porelo sub-issue | Under its issue, in that issue's repository, with its own number; never under another sub-issue |
| `blockedBy` | GitHub's issue dependency, "blocked by", on an issue of the project |
| `waitsOn` | GitHub's "blocked by" on an issue the project does not hold, such as one of another owner's repository |
| The id | As the GitHub adapter gives it, `<repository>#<number>`: its repository, lowercased, and GitHub's number |
| The state | The project's own field `Status`, whose options are the workflow's states in order |
| Priority | The organization's single-select issue field `Priority` |
| Size, risk, worker | The project's single-select fields `Size`, `Risk`, `Worker` |
| The order within a priority | The number field `Rank`, sorted by the planner |
| What is true now | The issue's body, as sections |
| The course in time | One comment per stage |
| What each run of a task took | One comment per run, on each issue it worked |
| The sums of the runs | The number fields `Minutes`, `Tokens`, `Stages` |
| The estimate | The number field `Estimate` |
| Minutes waited on a machine | The number field `VM minutes`, which the planner reads and never adds to |

The planner uses 9 fields of its own on the project, which a person adds to it. A GitHub project holds at most 50, 13 of them GitHub's own.

## The body

### Contents

- **Sections:** The body holds what is true now, in these sections: the line of what the issue
  covers first, then *Why this size*, *What must be true*, *Plan*, *Acceptance*, *Open questions*, *To be checked* and
  *Findings*.
- **What must be true:** *What must be true* of one paragraph stands as the paragraph its lead `**What must be true.**`
  opens; one of several paragraphs, or one the lead cannot hold, stands as a section `## What must be true` of its own,
  and the planner reads either form.
- **Stories and issue details:** A story's body opens with *What a user gains* and *The test*, each a paragraph after
  its lead, and an issue's body holds its task, role, severity and kind where it has them. A story may hold a
  paragraph of what it covers and *What must be true* too: what it covers stands first, *What must be true* of one
  paragraph after it, before *What a user gains*, and *What must be true* of several paragraphs as the section
  `## What must be true` above every other section, after *The test*.
- **Stage results:** A stage result overwrites the sections its kind writes, and leaves every other byte as it was.
- **Fenced headings:** A heading inside a fenced block is no section.
- **Time and history:** No times and no stage history stand in the body.

### Unambiguous sections

A result is written into the body only when the body splits into sections unambiguously:

- **Closed code blocks:** every code block closes.
- **Fence ambiguity:** none runs over a heading-shaped line together with a fence of its own kind at least as long (the
  sign of a fence left open by hand that pairs with a later block's).
- **Fences under skeleton sections:** none opened under a section of the skeleton holds a line shaped as the heading of
  one.
- **Fences before sections:** none opened above the first section holds a heading-shaped line or a lead.
- **HTML blocks:** every HTML comment, `pre` and `details` block closes and holds no heading-shaped line.
- **Heading form:** every line Markdown reads as a heading of the first or second level is written as `## ` and a name.
- **Skeleton sections:** no section of the skeleton stands twice.
- **Leading paragraphs:** no leading paragraph stands twice.
- **What must be true:** *What must be true* does not stand both as the lead's paragraph and as a section.

- **Indented fences:** A fence indented by a tab is indented code, no fence.
- **Permitted layout:** A person's own headings may repeat, and the leading paragraphs may stand in any order; a missing
  one is added where the skeleton puts it.
- **Ambiguous body:** Otherwise the body stays as it is, the result's `Status`, fields and stage comment are still
  saved, and the board names the issue by its repository and number with the first thing to repair, such as "the code
  block opened in line 12 under Plan never closes".
- **Reads:** A read takes such a body and shows the issue.

## The stage comments

### Stage record

- **Comment contents:** Each stage is one comment, written with the person's access, so GitHub shows the person as its
  author. It starts with the line `<!-- porelo:stage -->`, says the stage and its result in words, and holds a JSON
  block: a key, the stage, the result, the actor, the model and the effort.
- **No figures:** A stage's comment holds no figures and adds to no field. What an older one holds of them is ignored.
- **Stage key:** The key names the task and the stage, so a stage written twice is kept once.

A stage ends at the comment's `createdAt`, the second GitHub wrote it. A person's move is no comment: GitHub's timeline
shows each `Status` change with its time, its actor and the states before and after.

### Closing reasons

- **Closing reason:** A move into a closed state may carry the person's one sentence why: what was built, or why not.
- **Where it is written:** It is written as a comment after the close, on the story whose shown state the move makes
  closed and on each issue the move closes; when the story stands in that state already, the same move sent again, each
  issue of it standing there too keeps the sentence, so a comment that failed is written then.
- **Issue moves:** An issue's own move in the same batch keeps its own sentence or none.
- **Comment format:** The comment's first line is `<!-- porelo:closing <state> <hash> -->`, where the hash is the first
  twelve hexadecimal characters of the sentence's SHA-256, then `<state>: ` and the sentence as one code span, so
  nothing in it mentions a person, references an issue or shows a link, an image or HTML.
- **Repeated moves:** The marker is read before the write, so the same move sent again after a comment that failed
  writes only what is missing and never one twice, while a new sentence after a reopen is written again.

### What a run took

- **When:** Once a run of a Porelo task ended, whoever started it, each issue the task worked gets its part of the run's
  minutes added to `Minutes`, its part of the new tokens to `Tokens`, and one to `Stages`. Porelo measured both; what an
  agent says of itself is never added. A task that names no issue, as an analysis's agents do, adds nothing. `VM minutes`
  stays as it is, since Porelo measures none.
- **New tokens:** Input, cache writes and output count; cache reads do not. Reasoning is inside the output already.
- **The part of an issue:** A sub-agent named as an issue gives that issue its time; the rest of the run is split evenly
  among the issues. Tokens are split as the minutes are.
- **A later run of the same task:** Porelo's record sums all runs of a task. So its tokens are the sum less what the
  issue's comments say was counted before, and its minutes start with the run's own first call, without the pause
  before it. Where a run ended and the next began before the planner saw the end, the tokens come with the next run and
  the minutes of the earlier one are not known.
- **The comment:** Each issue gets one comment per run, which starts with `<!-- porelo:figures -->` and holds the task,
  the run, what was added, the task's tokens so far and the fields as they stood before. It is sent on its own, and
  the fields in a second request once GitHub took it: GitHub can refuse a comment and take the fields of the same
  request, as it does where it limits how fast comments are made. Fields an earlier run's save left out go before the
  comment, in a request of their own too. So each ended run costs one call more than a single request would.
- **Interrupted:** The comment is what is known after a stop, so a save cut off between the comment and the fields is
  finished by the next try, or by the next run's save, from the figures the comment holds. A run whose comment stands is
  never added twice, and one sent again never takes back what a later run added.
- **A person's value:** A field without a value counts as 0. A value a person set stays, and later runs add to it.
  One exception: a field set back to exactly the value before the last run reads as cut off, so the next run adds the
  last one again.
- **Two planners at once:** A save guards the fields, not the comments. If one planner stops right after its comment
  while another saves to the same issue, the first one's run can be missing from the sums.
- **Board:** The board shows the number fields as GitHub holds them and never reads the comments.
- **Invalid values:** A field the board reads as none, a sum that would pass the field's bound, or a comment of this
  kind that cannot be read refuses the save, naming the issue. So does every later run until a person mends it.
- **Whose comments count:** Of the comments with a mark of the planner, those of a run's figures, a stage, a closing
  reason and a readiness reason, a save counts only those whose author is an owner, a member or a collaborator of the
  repository. One of any other author, broken or not, is passed over, since anyone can comment on a public repository.
  One for which the tracker names no author counts: left out, a run sent again would be added twice.
- **Bounds:** The bounds are one rule for the board and the save: `Minutes` and `VM minutes` from 0 to 10,000,000,
  `Tokens` and `Stages` whole numbers from 0.
- **After a loss of the planner's state:** The planner keeps how far it has read each project's tasks. Without that it
  reads one day back; the comments keep it from adding anything twice.

## States and ids

### Status and priority

- **Status:** `Status` is the truth: an issue's state never comes from GitHub's open or closed, nor from the reason
  GitHub closed it for. A move into a closed state (Finished, Rejected) writes its `Status` and also closes the GitHub
  issue as completed or not planned, and a move out of a closed state or of one the workflow lacks reopens it. An issue
  whose open or closed state disagrees with its `Status` is shown with its `Status` and warned.
  - **Closed under an open state:** One GitHub has closed under an open state of the workflow is warned
    `ClosedUnderOpenState` and is neither proposed nor started, nor is an issue under it, and no new story takes it; a
    move or an edit may still name it, so a move into a closed state sets it right. A move from one open state to
    another, a stage result's included, leaves it closed, so a close by a person or a merge is never undone unseen.
  - **Open under a closed state:** One GitHub has open under a closed state is warned `OpenUnderClosedState` and holds
    nothing: it counts as done, and the issues it blocks may start.
  - **Setting it right from the board:** A move of such an issue into the state it shows closes it, or reopens it, on
    GitHub, so the warning goes.
  - **Close reason:** A closed issue whose `Status` names another closed state than the reason GitHub closed it for
    stands in the state its `Status` names, unwarned; a move between the two closed states sets the reason.
- **Story state:** A story is closed by GitHub's close alone: closed, it stands in the workflow's first closed state,
  or in its second when GitHub closed it as not planned, a duplicate included, and no `Status` is written when it is closed.
  An open story follows its issues in states of the workflow, and one with no issue left to
  follow stands in the state its `Status` names. When its issues all stand outside the workflow, or those inside it
  are all closed while another stands outside it, it takes no state, warned `NoState`. In a workflow with a
  pre-analysis, one with no issue left whose `Status` names a state after it and before the building keeps that state,
  warned `PreAnalysisMissing`; the warning holds nothing back, and no analysis starts.
- **GitHub's own project workflows:** The project's built-in workflows "Item closed" and "Item reopened" must be turned
  off: each sets a `Status` of its own after a close or a reopen and so writes over the state the planner or a person
  gave the item.
- **Priority:** An issue's priority is read from the organization's issue field `Priority`: Urgent is Highest, and High,
  Medium and Low keep their words. An empty one is none, and any other option is none too, warned `UnknownPriority`, and
  sorted as Medium. A story without a `Priority` is shown as Medium and warned `NoPriority`, one with another option as
  Medium and warned `UnknownPriority`. A project field named `Priority` is neither read nor required.
- **A story's priority follows its issues:** A story stands at or above the highest priority of its open issues, those
  not closed and not in review or later, with their sub-issues. An issue given a priority above its story's, or joining
  a story of a lower priority, raises the story in the same save, and an answer names it; a new issue without a priority
  counts as Medium where the tracker has it. A story that cannot be set, such as one the board holds back, refuses the
  issue's priority instead. A story's priority may be set higher than its issues' but never lower, and a call that
  lowers the issues and the story together is saved. A breach made by hand on GitHub stays shown on the board as
  `StoryPriorityBelowIssue` until a person or a later raise sets it right.
- **Unsupported priority:** The adapter names no option for Lowest, so a priority Lowest is refused before any call, as
  a priority the planner does not know is: an edit of an issue's fields or a story's priority as `MoveNotAllowed`, a new
  issue as `IssueNotAllowed` and an idea or a story made from issues as `IdeaRefused`, each HTTP 422.
- **Writing priority:** A new issue is made with its priority; one the tracker answers without it is partly saved and finished by the next try.

### Warnings and references

- **Warnings that hold no work:** Shown with a warning that holds no work: a story under an issue, without it; a story's
  line under *Also needs* that names no issue the board shows; a story's sub-issue outside the project; a body longer
  than the planner reads, without it; a `Size` the planner does not know, as none; and a number field that holds no number in
  its range, as none, the warning naming the field.
- **Story rule breaches:** The board names, as on any store, each breach of the stories' rules: an open issue past the
  first state in no story, a story ranked below its open issues, a story with no issue and no given state, a given
  state its issues do not fit, a finished issue that waits on an open one, a closed issue with an open sub-issue, and a
  finished story with an issue that is not closed, one in review or in a state outside the workflow too. While a
  story's issues are not all known, only an issue whose parent is archived is named as in no story, since that story
  may name any other. A breach leaves nothing out and holds no move back.
- **Tracker reference:** An item is known by the reference its tracker's adapter gives alone, and no field holds another
  id. The planner takes that id as it is and reads nothing out of its form, so another tracker's may look otherwise; the
  adapter also gives the key ids are sorted by, a short name to show and the name a commit uses. An id is at most 128
  ASCII letters, digits, `.`, `_`, `#` and `-`, starts with a letter or digit and holds no `..`. An old id, of an item
  carried over from the former Markdown files, is matched to nothing: old commits, velocity rows and task records stay
  under it.
- **Issue types:** An item of the issue type `Story` is a story; every other item of the project is an issue, and the
  label `story` is neither read nor written. Issue types exist only on an organization's repositories, so a project of a
  personal account holds no story. An item of the type `Story` outside the project's own repository is shown as an
  issue, warned, with the issues under it.

### Issues not on the project

- **Board offer:** An open issue of a repository `project.yml` names that is no item of the project, as one made by hand
  on GitHub is, is answered in the board's `unlisted`, apart from the stories, and the window shows it under "Issues not
  on the project", its title, its author's login and how the author stands to the repository as plain text and its link,
  built from its repository and number, opened only when it is HTTPS.
- **Complete reads:** The list is read at each whole read of the board, each repository's to its last page; a
  repository the tracker refuses to list keeps the list last read of it and is named as a fault, and a page whose
  cursor repeats an earlier one ends the read as unreadable.
- **Author information:** A login of no login's form is left out, and the window shows none; the author stands to the
  repository as `owner`, `member`, `collaborator`, `contributor` or `none`; neither stands in a fault or a log line.
- **Story or issue:** It is a story when its issue type is `Story` and it is in the project's own repository, and an
  issue otherwise; the label `story` does not decide it.
- **Complete reads:** The list is read at each whole read of the board; a repository not reached keeps the list last read for it and is named as a fault.
- **Revision:** A new or retitled one changes the board's revision.
- **Excluded items:** Only an item without a valid reference, one of another owner and one of a repository `project.yml`
  does not name are left out and named as a fault; an item without an issue is left out unnamed.

### Edited and held items

Every other item a person edited into something the board cannot hold is shown, and the issues under it stay under it.

- **Work restrictions:** Most are warned so that no work, move or edit starts on them:
  - **Story type:** an item of the issue type `Story` outside the project's own repository is an issue.
  - **Parents:** a parent outside the project, a parent in another repository, a parent whose parents lead back to the
    issue, and a parent that is a sub-issue itself are cut. A parent whose item is archived is no parent outside the
    project: see *Archived parents*.
  - **Story blocker:** a story as a blocker is dropped.
  - **Unplaced links:** a link to an issue the board does not place - a blocker archived while GitHub has it open, or
    one whose id names two items - is cut.
- **Story under an issue:** A story under another issue is shown without that parent and named as a fault only.
- **Archived parents:** An issue whose parent, a story or an issue, is archived is shown without it, warned
  `ParentArchived` with the parent's reference. No work starts on it or on an issue under it, while every move and edit
  may still name it, so an issue left open under a finished story can be closed. GitHub's list of items leaves out an
  archived and a removed one alike, so the planner reads each parent off the board by name: at each whole read, when a
  change names the parent or an issue comes under it, and when the issue is read anew. A parent that read does not
  tell archived is outside the project (`ParentOutsideProject`).
- **Archived blockers:** A blocker GitHub has closed and archived, as its own "Auto-archive items" workflow does with
  finished work, is a wait that is done, as a closed blocker outside the project is.
- **Duplicate ids:** Should two items ever give one id, both are shown, each warned, and neither is worked, moved or
  edited until one id changes. GitHub keeps one repository name per owner whatever its case, so this is a guard, not a
  case a person is expected to make. An archived item of an id a live item holds is no second copy: the board and every
  write take the live one.
- **Links to held issues:** No edit adds an issue held back to a story or as a blocker, nor takes one out; one kept in a
  story's list may still be reordered.
- **Partial pages:** An item whose sub-issues, blockers, labels or field values were not read whole is shown as far as it was read, warned, and its story says that an issue of it may be missing.
- **Unknown worker or risk:** An issue whose `Worker` or `Risk` is an option the planner does not know is shown as an
  agent's and at the highest risk, warned, and held: no work starts on it until a person sets an option the planner
  knows on GitHub. A sub-issue held for its `Risk` still raises the care of a task over its parent to the highest.
- **Held descendants:** Every issue under a held issue, at any depth, is held with it, its own warnings or none. A
  sub-issue may still be moved while its parent is held for its `Status` alone, as the parent may be, and moved or
  edited while its parent is held only because GitHub has it closed under an open state; under a parent held for
  anything else, its move is refused too, even when its own `Status` is outside the workflow.
- **Incomplete stories:** A story the board cannot show whole - an issue of it outside the project or left out, an
  `Also needs` line that names nothing, or one read past one page - is never moved to a completed state; it may still be
  rejected. Without a `Status`, it never follows its issues into a closed state: when every issue shown is closed, it
  stands in the workflow's last open state.
- **Missing or unknown Status:** An issue without a `Status` stands in the workflow's first state, open or closed on
  GitHub alike, warned only when GitHub has it closed; no save writes its `Status` until it is moved. An issue or a
  story whose `Status` is outside the workflow is shown in that state under its story, or with its issues, warned
  `StateOutsideWorkflow`, and warned for any other fault besides; no work starts on it, and a move into a state of the
  workflow repairs it.
- **Board revision:** The board's revision is made of the items as GitHub holds them, whether their labels or field
  values lie past one page among them, of the faults, and of the parents off the board that are archived, never of the
  warnings, which follow from these.

### Waits and building work

- **External blockers:** A blocker the project does not hold leaves its issue on the board, waiting on it: `waitsOn`
  names it by the adapter's reference, `owner/repository#number`, with whether it is done and its link. A blocker the person's token cannot read
  is named as a wait on something not readable, never as done; so is each blocker GitHub counts but leaves out of the
  ones it names, with no reference.
- **Building work:** Building never starts on an issue while a blocker of it is open: a blocker on the board neither
  closed nor in review, a wait not done, or a wait whose state could not be read. Only the building work is held back;
  analysis, estimation and the other work move a blocked issue with its story. A start into the building work reads the
  offered issues' waits once more and refuses on an open or unread one; a run already started goes on when a wait opens
  again.
- **Wait refresh:** The GitHub adapter reads the waits again as the repositories they stand in change.
- **Blocker limit:** A blocker counts toward the 50 blockers GitHub takes for an issue whether the board holds it or not.
- **Fault identity:** A fault names the item by its repository and number, never by its title or body.

## Writes

### The check before a write

- **Access:** A move, a worker, a priority and a stage's result are written with the person's own access, without a
  commit.
- **Item check:** Right before it writes, the planner reads the items it writes again, by name, and refuses the save, naming the
  item, when a person changed one of them since the board was read: a field value, `Status` included, its parent, its
  sub-issues, its blockers, its labels, its open state, its title or its body.
- **Concurrent change:** GitHub takes no condition on a write, so a change made in the moment between that read and the
  write is not caught.

### Dates and who asked in a text

- **Calls checked:** A new issue, a new story, an issue's or a story's text, a board change's new and changed issues, a
  stage's result (its plan, findings and, for an analysis, what is to be checked), an analysis's answer that is written
  into an issue and the words for the assistant are checked before anything is written or recorded. A title is
  checked as one line.
- **Only new lines:** Each part is compared with the part the item holds; a line the part held already is never
  checked, wherever it now stands. A line inside a code span or a fenced code block is not checked.
- **Dated line refused:** A line that carries a date, such as `2026-11-26`, `November 26` or `26 Nov`, refuses the
  write (`TextDated`, HTTP 422), naming the item (`new` for one not yet made), the part, the line's number and the line.
  A date inside a longer token, such as a file name, a path or `CVE-2026-114938`, is no date.
- **Who asked warned of:** A line that names who asked for it, such as *at the request of* or *on behalf of Agent* and
  a name, refuses the write until the body carries `confirm: true` (`TextNeedsConfirm`, HTTP 409), naming the item and
  each such line as `<part> line <n>: <line>`. The same body sent again with `confirm: true` writes it.
- **Board change:** In a board change each item is checked on its own: an item with such a line is refused, the others
  are written.

### Field values and partial saves

- **Requests:** The GitHub adapter sends a save's parts in requests its tracker takes and, after a request that fails midway, reads back what was applied and sends only the parts not applied. What is still not applied ends the save as partly saved, naming every item not known to be written, wherever the save stopped.
- **Partial saves:** GitHub has no transaction: a save of which GitHub took a part, or a call GitHub took without
  answering, is refused as partly saved, naming the repositories a part was saved in, and the board is read anew.
- **Write order:** An issue's body is written first, a stage's comment next, then its close or its reopen, and its
  field values after that, so a body or a stage comment GitHub refuses leaves the issue in its state, and the same
  result is taken again; a stage comment refused after the body was written makes the save partly saved. A
  write cut off between the close or the reopen and the field values leaves the issue warned, closed under its open
  `Status` or open under its closed one, and the same move again writes the `Status`.
- **A story's `Status` follows its issues:** A save that moves, makes or adds an issue of an open story, or changes the
  story's list of issues, writes the story's `Status` last, in the same batch, where it is another than its issues give
  it. An issue moved by hand on GitHub changes its story's `Status` with the next save that moves, makes or adds an
  issue of that story; the planner goes over no standing story for it. A state the field has no option for is written
  for no story. Where GitHub refuses the story's `Status` alone, the save stands and says so, the log says why, and the
  next such save writes it again. The planner's own write of a story's `Status` is no change a save of the story or
  an analysis is refused for; a change by anyone else is.
- **Fields and options:** A save sets values and never creates a field or replaces its options.

### Status options

- **Workflow states:** The planner never sets the `Status` options: they are the workflow's states as the person set
  them on the project, the closed ones included, and an item whose `Status` is an option the workflow does not have is
  warned. A state the field has no option for is named among the board's faults, and a move into it is refused; when
  the field still holds that state under the name it had before the planner's workflow renamed it (`Preparing for
  Backlog`, now `Backlog check`), the fault names the option to rename and its new name, since GitHub keeps an
  option's items only through a rename, never through a second option.
- **In Pre-Analysis:** A project whose workflow has this state, as the planner's own has, needs the option in `Status`,
  added by a person once per project. Without it a story without issues cannot be accepted: no assistant starts, and the
  answer says which option is missing.
- **Stage body sections:** A stage's result overwrites the sections of the body its kind writes and no other byte.

### New issues and ideas

- **Access and id:** A new issue and an idea are added with the person's own access too, and get no `Id`.
- **Validation:** Before its first call the planner checks the version the window saw of the story it names, if one, the
  repositories, every field and option it sets and each body, so what the project cannot hold is refused with nothing
  made.
- **New issue:** A new issue is made in its repository with *What must be true* as the lead's paragraph followed by the
  caller that proposed it (`proposedBy`), or, for a text of several paragraphs, as a section of its own below the
  caller's paragraph, with
  its `Priority` (Medium, or the idea's priority); it is added to the project, and given the workflow's first state in
  `Status`, its `Size` when given, `Worker` and the `Rank` after the last issue of that priority.
- **Whole text:** A text that opens with a second-level heading and holds `## What must be true` is the new issue's
  whole body: each of its second-level sections stands as its own. It is refused with a section twice, a code block left open, or a section
  *Operator decisions*, *Also needs* or *Attachments*.
- **Proposed by an analysis:** A new issue an analysis's agent proposes is checked so when the agent gives its result;
  a refusal goes back to the agent, and its earlier result stays. One in the project's own repository beside others,
  where no task starts, is refused too, naming the repositories it may lie in, and again at the acceptance.
- **Rejected text:** Any other *What must be true* holding a heading of the first or second level or leaving a code block open
  is refused.
- **Idea story:** An idea's story is made first in the project's own repository, of the issue type `Story`, its gain and
  its test in its body, given `Priority` and `Rank`; then each issue is made, they become the story's sub-issues in the
  idea's order, and the story's `Status` is written after them. An idea without issues makes its story alone,
  with the workflow's first state in `Status`.
- **Issue type permission:** A story made or found without its type stops the write.

### Adding an issue not on the project

- **Access:** An issue offered under "Issues not on the project" is added with the person's own access, in one save.
- **Offer and version check:** The planner checks the version the window saw of the issue and that the board still
  offers it, then reads the issue right before the write: one GitHub no longer holds is no longer offered; one that is
  closed, moved to another repository or already an item of the project, as when a person added it on GitHub meanwhile,
  is refused as changed (ItemChanged), and none of these writes anything.
- **Held items:** One the board would show only as a warned issue no work starts on is refused with nothing written,
  naming its warning:
  - **Story type:** of the type `Story` outside the project's own repository (`StoryOutsideOwnRepository`).
  - **Unplaced parent:** under a parent that is no item of the project (`ParentOutsideProject`), that is archived
    (`ParentArchived`) or that the board does not place, as one listed apart outside the workflow or left out
    (`DependsOnUnplaced`).
  - **Nested sub-issue:** under a sub-issue (`SubIssueOfSubIssue`).
  - **Cross-repository parent:** under an issue of another repository (`ParentInOtherRepository`).
  - **Blockers:** blocked by a story (`BlockedByStory`) or by an item the board does not place (`DependsOnUnplaced`).
  - **Story blocking work:** a story that blocks an item of the project, which the board would then show only as a
    warned issue (`BlockedByStory`).
- **Incomplete blockers:** One blocked by more issues than one read names is refused too, since not all its blockers can
  be checked.
- **Stories outside the own repository:** A story of another repository is not offered at all, since as a project item
  it stands on the board only as a warned issue no work starts on; a note among the faults names it.
- **Initial values:** An issue is then added to the project and given the workflow's first state in `Status` and
  `Worker` Manual, so no agent takes an issue nobody chose, the `Priority` it holds, or Medium when it holds none, and
  the `Rank` after the last issue of that priority, or of Medium for an option the planner does not know; a story is
  given `Priority` and `Rank` only, so its state follows its issues.
- **Partial saves:** An add GitHub refused writes nothing and is refused as such; once the add stands, or may stand
  after a call GitHub left unanswered, a stop is partly saved, naming the issue, since it then stands on the project
  outside the workflow until it gets its `Status`.
- **Project workflow:** A workflow of GitHub's own project that sets a `Status` on an added item writes after the
  planner and is seen at the next read.
- **Concurrent add:** A person who adds the same issue on GitHub between the planner's read and its add has values the
  add then writes over; that moment is the one left.
- **No longer offered:** An issue GitHub no longer gives is refused as no longer offered, and the board is read whole,
  so the offer drops it at once.

### A call that makes an issue

A call that makes an issue is sent once and never again blindly: one the tracker cannot say it made is held as a write
whose outcome is unknown, and the board is read anew before anything is made again; one the tracker made but whose
later step failed is finished on the issue it names. Once a call may have reached the tracker every stop is refused as
partly saved, naming the repositories, with the references of what the tracker holds, so the window reads the board
anew and never hands the same idea in again.

### Edits by hand

- **Access and item checks:** An edit by hand is written the same way, with the person's own access and after the same
  check of every item it touches, the issue and each sub-issue or blocker it links included.
- **Field values:** An issue's size, estimate, priority and rank are field values, one mutation, and a value the issue
  holds is not written again.
- **Sub-issue order:** A story's issue list sets its sub-issues: those it no longer names are taken out first, the new
  ones made its sub-issues next, then they are ordered as the list is.
- **Existing parent:** An issue that has a parent on GitHub already is refused, never taken from that parent.
- **Also needs:** One the story holds only under `Also needs` in its body keeps its place after the sub-issues and is
  refused taken out, since the edit leaves the body as it is; a list that moves it from there, or hangs a new issue in
  after it, is refused too, since GitHub orders sub-issues only.
- **Blockers:** An issue's blockers are added and removed as GitHub's "blocked by".
- **Refused writes:** A link or an update the tracker refuses is refused naming only the status it answered, since
  its own words may repeat what was sent; one refused after another was written is partly saved.
- **Comments:** A comment is written as the person's text, never one opening with the planner's own marker
  `<!-- porelo:`, and the board is not read again after it; a comment GitHub took without answering is partly saved, so
  it is not written twice.

### Text edits

- **Editable parts:** A story's or an issue's title and named parts are written by hand the same way. The parts an edit
  writes are an issue's line of what it covers, *Why this size*, *What must be true*, *Plan*, *Acceptance*, *Open
  questions*, *To be checked* and *Findings*, and a story's *What a user gains* and *The test*; a story's paragraph of
  what it covers, *What must be true*, *Plan*, *Acceptance*, *Open questions* and *To be checked* are written as an
  issue's are. A part may be removed with its lead or heading, but for what an issue or a story covers and *What must
  be true*.
- **Own sections:** An issue's or a story's second-level section under a heading of the person's own is written through
  `sections`, for example `{"heading":"Decided by the operator","text":"Chosen.","as":"Decided"}`. The optional `as`
  renames an existing heading where it stands. The new heading follows the same one-line rules as `heading`, must not
  already stand in the body or conflict with another entry, and must not be a part's heading or *Also needs*.
  A non-null text replaces the section's body up to the next heading of the first or second level; null removes the
  section with its heading and separator. A missing heading without `as` adds the section after the body's last line.
  Sections are applied in the order named. A repeated source heading, a reserved heading, or a text holding a heading
  of the first or second level is refused before anything is written. A removed section cannot also be renamed.
- **Loose paragraphs:** `setIssueText` takes `paragraphs`, for example `{"text":"Filed for later.","now":null}` to
  remove a loose paragraph with its separating blank line, or a non-null `now` to replace it in place. A loose
  paragraph stands above the first section, opens with no named lead, and is not the first paragraph, which covers
  the issue. Its `text` matches the whole original paragraph exactly, including spaces and internal line endings but
  excluding its final line ending. A missing or repeated target is refused, naming its request entry and, for a
  repeated target, the lines where it stands. All targets are resolved against the body
  read before any replacement; paragraph edits precede named parts. A replacement is one paragraph with no lead or
  heading. A target may be named only once.
- **Reading editable text:** `getIssueParts` answers `sections` by the person's own headings and `paragraphs` as their
  exact target texts, beside the named `parts`. Named headings and *Also needs* stay out of `sections`; leading parts
  and the covers paragraph stay out of `paragraphs`. When the text cannot be split unambiguously, all three are null
  and the whole `text` and the `fault` are given instead.
- **Untouched parts:** *Also needs*, the headings of the person's own that no edit names, the fields and the stage
  comments are never written by it.
- **What must be true:** *What must be true* is written as its lead when its text is one paragraph and as its section
  above every other section otherwise, the other form taken out.
- **Body validation:** The new body is built from the body the board read, part by part, and written only when the body
  splits into sections unambiguously before and after; a part whose text would open a part of its own, leave a code
  block, an HTML comment, a `pre` or a `details` block open, or grow the body past the 65,536 characters GitHub takes is
  refused before anything is written.
- **Version and body check:** The edit is checked against the version the window saw of the item, and right before the
  update the item is read again and compared, title and body included; the body sent is built from exactly the body that
  read confirms, so a section not named keeps every byte.
- **Concurrent text edit:** GitHub takes no condition on an issue's update, so a person's edit made in the one round
  trip between that read and the update is overwritten; it stays in GitHub's own history of the body and in the title's
  rename event.

## Access

The planner reads and writes with the person's own GitHub access, the token Porelo's vault lends it for the forge's
address. The token needs Issues and Contents on the repositories and Projects on the organization. It never stands in a
message, a fault or a log line.

- **Held for saves:** A save asks neither Porelo for the token nor Git for the project's files while the planner holds
  them, in memory only, each at most the hold bound old, counted from the start of its ask. The hold bound is
  `planner.tracker.poll-interval` (three minutes by default) times the factor `polling`, so a larger factor lengthens it.
- **Reads ask:** A poll, a look, a reload and a read of the board ask each time, and renew what is held.
- **Renewed beside the saves:** At two thirds of the bound, both are asked anew if a save used them since; an idle
  project asks nobody. Where a refresh fails, the save that finds nothing held asks for itself, once within its call.
- **Dropped at once:** The token goes when GitHub refuses it, at any answer of Porelo that the vault is locked, when a
  project is closed and when the planner stops.
- **After a lock:** Until an ask is answered that the vault is locked, the planner can still write, for at most the hold
  bound after the lock.
- **Project files:** A save may run under project files up to the hold bound old.

`project.yml` names every repository on one host and under the tracker's owner, by https address
(`https://<host>/<owner>/<repository>`) or by ssh (`<user>@<host>:<owner>/<repository>`). The token is asked for
`https://<host>` either way; with ssh centrals, Git reads the own repository with the person's own login.
