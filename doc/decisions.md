# Decisions

What holds and why: one row per decision, and its full text below.

| Covers | What holds |
|---|---|
| Store | [A store takes a change at once](#a-store-takes-a-change-at-once) |
| Build | [One native executable of four parts](#one-native-executable-of-four-parts) |
| License | [Everything the executable links is under the LGPL or more permissive](#everything-the-executable-links-is-under-the-lgpl-or-more-permissive) |
| Work | [A story's work is recorded on the computer it runs on](#a-storys-work-is-recorded-on-the-computer-it-runs-on) |
| Access | [The planner asks porelod over its socket](#the-planner-asks-porelod-over-its-socket) |
| Work | [A planner starts and follows its projects' tasks through Porelo](#a-planner-starts-and-follows-its-projects-tasks-through-porelo) |
| Access | [The planner reads its projects from Porelo](#the-planner-reads-its-projects-from-porelo) |
| Access | [One planner per person](#one-planner-per-person) |
| Store | [The planner keeps its own clone](#the-planner-keeps-its-own-clone) |
| Store | [The store owns the checks and records of its stories and issues](#the-store-owns-the-checks-and-records-of-its-stories-and-issues) |
| Access | [Only its account reaches the planner](#only-its-account-reaches-the-planner) |
| Access | [A lent login is Porelo's alone](#a-lent-login-is-porelos-alone) |
| Access | [A save takes a token held for one poll interval](#a-save-takes-a-token-held-for-one-poll-interval) |
| Work | [A story is the sum of its issues](#a-story-is-the-sum-of-its-issues) |
| Build | [The planner is built for Linux alone](#the-planner-is-built-for-linux-alone) |
| Work | [Plans need the Matrix homeserver itself, not a kind of installation](#plans-need-the-matrix-homeserver-itself-not-a-kind-of-installation) |
| Work | [A plan's new tasks share a chat, and a reader of unreviewed work is not in it](#a-plans-new-tasks-share-a-chat-and-a-reader-of-unreviewed-work-is-not-in-it) |
| Work | [A move is saved at once, warned where it can do harm](#a-move-is-saved-at-once-warned-where-it-can-do-harm) |
| Store | [The adapter owns the board's cache; the planner keeps no board content on disk](#the-adapter-owns-the-boards-cache-the-planner-keeps-no-board-content-on-disk) |
| Screen | [A store's text is shown in its own format, never reaching out](#a-stores-text-is-shown-in-its-own-format-never-reaching-out) |
| Work | [A run's refused save is saved again by its run](#a-runs-refused-save-is-saved-again-by-its-run) |
| Store | [The stream tells the board first and the runs after it](#the-stream-tells-the-board-first-and-the-runs-after-it) |
| Store | [The tracker never asks the planner](#the-tracker-never-asks-the-planner) |
| Store | [A tracker that cannot keep a save says whether it stands](#a-tracker-that-cannot-keep-a-save-says-whether-it-stands) |
| Work | [Plan throughput is frozen from ordinary finished rounds](#plan-throughput-is-frozen-from-ordinary-finished-rounds) |
| Access | [A task acts on a plan by its offer, not by its name](#a-task-acts-on-a-plan-by-its-offer-not-by-its-name) |

## A store takes a change at once

A state change is written straight to the store the project's `planner.yml` names - GitHub's tracker with the
person's own login, or a directory on the person's computer - with no gate and no review, as a database would take
it. The store sits behind an interface, so the rest of the planner knows no tracker, and a project whose
`planner.yml` names no tracker is refused, since no repository keeps its stories and issues.

The planner never asks for a login. Git runs without a terminal prompt or a password dialog; a missing or expired
login is refused at once and shown in the window, since a background process that waits on a prompt nobody sees
hangs the board.

## One native executable of four parts

The planner is one GraalVM native executable. `core` holds the planning rules without Spring, `store/api` the store's
interface, `store/git` the reading of the project's own repository, with the stores of GitHub and of a local directory
beside it, and `app` the Spring Boot application; the first three are libraries compiled into the last. So the rules
are proven by fast unit tests, and everything the executable holds must work without reflection the native image
does not know of.

## Everything the executable links is under the LGPL or more permissive

The planner is LGPL-3.0-or-later. A native executable compiles every library it uses into itself, so a library under
the GPL would make the whole executable a work under the GPL. Each library it links is therefore under the LGPL or a
more permissive license.

## A story's work is recorded on the computer it runs on

Which tasks belong to a story, the reading rounds used and allowed, the findings and every reader's answer are kept
in a file of the planner's own on the computer the tasks run on, not in the store. Only the states go into the
store. A lost record leaves every issue in its right state, without its counts and findings; findings never become
public text in a repository or a tracker.

A run ends with its story: a run whose story is gone from the store is dropped, and a story saved anew under an old
ID starts without it. Accepted risk: a story written outside the planner under a reused ID, while the planner never
read the board without the old one, still takes over the old run. It stays until such a case is seen; keeping the
story's identity from the store with its run would close it.

## A planner starts and follows its projects' tasks through Porelo

The planner asks Porelo for each task of its runs and follows them there: a task is started when Porelo's record of it
stands, ended or stopped when the record names an end, landed when its work left the gate, and only the record says so.
A change seen twice is taken once, since a run's saved offers say what it was told; an answer the planner could not
read tells nothing, and a task missing from a list is no end. When the person stops a run the planner stops the tasks
it started, found by the key their offers started them with, and never another task. A task that holds work Porelo
will not drop stays with its lane, and the person is asked with Porelo's words; "nothing to stop" counts only once the
record shows an end.

## The planner reads its projects from Porelo

The planner plans the projects Porelo lists on its computer and keeps none of its own: no file of projects, and no put
or delete of a project by the window. A person adds a project to Porelo once, and every part sees it, with no window
open. The rule is the planner's: a project is planned here unless its host names a host and this computer is not that
host; an absent host keeps the last decision, and with none the project is not planned and is answered `unknown`, so a
computer that has not yet read its host never opens a project another host carries with the person's token. A list
that cannot be read changes nothing, since reading it as empty would close the projects a person works in.

## One planner per person

A planner serves one person, on their own computer or under their own account on a host, with their own Git login
and clones; several people on one host each start their own. A planner shared by every user of a host would
have to keep each user's Git login or write under an account of its own, which no longer shows who moved a story, so
it stays an idea until that is decided.

## The planner keeps its own clone

The planner reads a project's own repository - `project.yml`, `planner.yml`, the workflow and the work rules - through
a clone of its own, not through the read-only checkout a task gets. That checkout is assembled only when a task
starts, on the machine the task runs on; a project read through the window would need a running window and a
reachable machine, and on Windows or a Mac there is no such machine at all. Only the person's assistant reads the
project's repositories as one tree, since an agent needs one.

## The store owns the checks and records of its stories and issues

The checks of stories and issues belong to the store that keeps them; a store kept in an outside tool checks as that
tool does. Recording an issue's stages belongs to the
store too, and so do the minutes and new tokens each task adds to its issues. The velocity does not: `core` computes it
from the finished issues of the board alone, never from Porelo's records, so every store has it alike and it holds after
the computer that ran the tasks is gone. Until five issues of a size are measured, `stats/seed.csv` of the project's own
repository gives what an issue of the size is expected to take; the velocity never shows that figure as measured. Every repository's issues are checked against the project's one workflow. The planner reads no issue
prefixes from `project.yml`: a tracker names an issue by its own reference, and the planner hands a task its issues
and phase as parameters of Start.

## The planning screen is a building block of the window

The window hosts building blocks by one contract and knows none by its function. The planning screen implements that
contract, so planning changes without a change of the window, and a window without planning carries nothing of it.

The place of a page is the block's own text: the window keeps it and never reads it. It starts with a version, and a
text of another version opens the board, so a saved place never stops a start.

The screen keeps its own structured place, boards and start steps; only its edge speaks the contract. A vault unlock
and a forge token are asked of the window for this computer's planner alone, since the vault asked is this computer's.

The block starts no task: it orders the work from the planner, which starts and follows the tasks itself. Through the
window it opens a task for the person and has the keys certified that the planner's starts draw. A run's offer is in the
planner's work record before Start is asked: an offer started twice is two agents on one piece of work. The task of a
start that got no answer is found by the offer, its key, and never made twice; where Porelo knows no such task after a
restart of the planner, the person is asked.

Its rows in Needs you are whole panels of the block, since the window cannot tell when one is over: a row stays as last
read while its board is gone, not live or not read whole, and ends only on a whole board that no longer says it. What
the person marked seen and the board's view choices are in the window's store; losing them says a row again, no more.

The block finds, starts and follows this account's planner itself, so the window knows no planner. It asks the window
only to run a command, type a line and name the runtime directory; where none is named it looks for none, so it never
reaches a planner the window did not mean.

## Only its account reaches the planner

The planner listens on no port, only on two Unix sockets in a folder of the account's runtime directory that only the
account may enter: `planner.sock` for the person and `tasks.sock` for tasks. What the socket a call came through is
decides who the caller is, never a header: every call over `planner.sock` is the person's, and over `tasks.sock` only
`GET /run` and a call a task signed with its certified key pass. A loopback port, which every account of the computer
reaches and which another account's process may bind once the planner ended, needed a token, a signature on every
call and a proof of every answer; a folder of the account needs none of them. A task's signature closes with the
digest of the 32 random bytes `GET /run` answers, new at each start, so a signature made for an earlier start fails.
The JDK binds a socket's path of at most 106 bytes; a runtime directory too long for that stops the start with a
line naming the path.

Accepted risks:

- **Every program of the account is the person.** A program running as the account reaches `planner.sock` and acts
  as the person, as it could read the person's files and clones anyway; a task, which runs apart from the account,
  reaches only `tasks.sock`. A task given the account's own runtime directory would change the answer.
- **A slow body holds a thread.** The planner reads a body of up to 1056672 bytes before it checks a task's
  signature, so a program of the account can hold a thread per slow connection; the exposure is the planner's
  availability to its own account.

## A lent login is Porelo's alone

When the window names Porelo's executable in `PORELO_EXECUTABLE` and the planner lends Porelo's login, only Porelo's
credential helper is asked for a project's https centrals: each call clears the helpers collected before it for that
address, names Porelo's with `useHttpPath`, follows no redirect and writes no trace. The person's own helpers no
longer apply to those addresses, so no other helper sees the token, and a central that redirects is refused until
`project.yml` names its new address. The executable and every directory above it must be writable by nobody but the
account or the system; a check that cannot run lends nothing. An ssh central gets no helper, and without the variable
the person's own Git configuration is the only one.

## A save takes a token held for one poll interval

A save takes the token and the project's files held in memory, at most one poll interval of a GitHub project old, since
asking Porelo and Git each time takes seconds. The accepted risk is a write for at most that long after a lock no ask
has told yet; polls never take the token held, so a lock is seen as soon. A lock the vault tells by itself would end it.

## The planner asks porelod over its socket

What the planner reads of Porelo - the project list, task records, reports, reviews, the limits line, the judging of a
task's signature - comes over porelod's HTTP socket through the clients generated from porelod's contract, one
connection per call, and a stream tells of a task's change. A call whose answer never comes is not sent again, since
porelod may have acted on it. One interface takes the place of a process per read and of parsing a command's output, and
an answer that does not come is an error, never an empty list. The socket is used only in a directory of the account
alone, when it is no link and when its listener runs as the account. The lent login stays with Porelo's executable,
since no value of the vault crosses the socket.

## Porelo holds unattended starts, the planner holds attended ones too

While Porelo lists a hold on the account's starts, such as the one after a restart of the host, the planner starts no
offer: unattended ones, which Porelo's own refusal would stop, and those the person pressed (With you, the assistant),
which Porelo's hold does not cover. It reads the holds before its first start and at each pass; an answer that names
none, cannot be read or holds a kind it does not know counts as a hold, and only an empty list says none. A kept offer
moves no issue, asks nobody and shows no refusal; the answer of its order says the start waits on the hold, so the
person sees why, and never a refusal left by an earlier look. The planner lifts no hold and says nothing of a
restart. The two rules lie together so that a person's restart of the host holds every start the planner makes, and
neither drifts from the other.

## A press lasts as long as the planner runs

A start the person pressed for (With you, the assistant) is kept in the planner's memory only, so that a restart never
starts a task ordered hours before, with nobody there. A press that waits when the planner ends is given up: the planner
gives back the keys its stock holds and tells in the order's answer that a waiting press ends with the restart and is
pressed for again. Offers the planner starts by itself, unattended ones, are kept in the run's record and go on.

## A story is the sum of its issues

A story is only a convenient way not to move its issues one by one, and it stands for their sum. Its state, what a
Start or a move of it allows, and what holds for it are always computed from its issues; the planner keeps no state
of its own for an open story. An open story moves only through a Start, which moves its issues, or by hand to close
it or to reopen it once closed. A story is set Finished only once every issue of it stands in Review, Finished or Rejected, so a story is never
closed over open work; that move takes its issues that stand where the work rules' last work leads, and only those,
to Finished with it, and only a person sets it. A story moved to an open state takes no issue along.

## A move is the tracker's, stopping a run is the plan's

A move of a story or an issue is an ordinary save: it takes no lock of the work record and names no plan, run or task.
The plan reacts once the move has ended: it clears what the run asked about the issue, lifts a halt, drops a refused
start, lets go of what the run had taken, and asks the person when a task still works on the issue. The work record
keeps the number of the last ended save it read, in the same write as the reaction, so a move that ended right before
the planner stopped is answered once after the start. The window asks the plan which runs a move touches, shows the
person their tasks once, and stops the run through the plan before it sends the move; the stop judges the move again,
so a run is not ended for a move that would be refused.

## The planner is built for Linux alone

There is no native Windows executable: a person on Windows uses the planner of the WSL distribution, whose packages
are the Linux ones. The planner's files are kept to the account by owner and mode alone, and no second way to read
owners and access lists has to be kept in step with it. A native Windows build would carry its own signing key, its own
installer and its own checks for one platform that WSL already serves.

## A move is saved at once, warned where it can do harm

A move on the board is saved as it is made, with no Save and no Undo; a mistaken move is moved back by hand. Since a
save reaches the store with no gate and no review, each kind of move first warns where it can do harm - running agent
tasks to stop, issues of other repositories moving along, states skipped, a story's issues not fitting its target -
and goes on only once the person confirms. A move into Finished or Rejected is not asked about as such, since it can
be moved back. A story moved to Finished takes its issues that stood where the work rules' last work leads on the
board before the batch, and only those, to Finished with it, each settled as its own move would be; the
warning lists every issue it takes. After a story move that takes issues, the board shows
them at once and the story where the planner wrote it once the board is read again right after the save. A move back
keeps the story's run as its history, so a new start counts on from it.

## A store's text is shown in its own format, never reaching out

A story's description and an issue's text come with the format the store's adapter names, an open name the window
does not enumerate; the screen renders Markdown and shows any other format as plain text. The screen renders the Dart
team's `markdown` parser's nodes itself, with no Markdown widget package, so it decides what a text can do: a link is
followed only for `https` with a host and no user part, through the window's guarded call; an image is never fetched
and stands as its alternative text; raw HTML is shown as text; control and direction characters are stripped from every
rendered piece, character references included. A text past a size or nesting bound is shown plain before it is parsed,
since the parser follows nesting by recursion. The text is parsed again on each rebuild of its page: within the bounds
that costs milliseconds, and a cache would hold a second copy of every description.

## The adapter owns the board's cache; the planner keeps no board content on disk

The tracker's adapter alone owns the durable copy of a board: its file, its change tokens, the marks of the repositories'
issue lists, the lag after its own writes and the one gate for the tracker's rate limit. The planner holds its board
in memory, and beside it the adapter's
change token, which it never writes, judges or compares: it passes the token back on its next look and replaces it only
together with the board the token describes, so an answer the planner never held is told again. A token the adapter
cannot place costs a whole answer from the adapter's copy, never a walk of the tracker. The planner keeps no rate state:
a limit keeps board and token, and the planner asks again after exactly the wait the adapter names. A failed read keeps
the board, marked unconfirmed, and is never a reason to read it whole.
Every whole read of the planner asks the adapter's `WholeBoard`, which the adapter answers from its copy once it has
caught up with the tracker; only a reload a person asks for, by the window's Refresh or the MCP server's
`refreshProject`, asks `Reload`, which has the adapter throw its copy away and read the tracker anew. A walk of a large
tracker takes minutes, so nothing the planner does by itself, a start, an opened project or a poll, may ask for one.
Two parts of the planner still stand beside this rule, and neither is a second owner. The reader keeps the end of the
last wait the adapter named, so the poll and a look do not ask inside it; it counts nothing, holds no budget and never
waits longer than the adapter said. The store keeps the order its reads and its saves' answers began in
(`ReadOrder`): an answer of a read begun before the planner's newest save of an item, or before a newer read of it,
is never laid over that item, and a whole answer begun before is laid with the newer items over it; a whole answer
begun after them replaces them. A save's answer counts as begun once Execute answered, when the adapter's cache holds
the write already. Beside that order, a save's answer alone is judged by version: an issue it gives is laid only
while the board held shows that issue at the version it had when the save began, since a read held in between may
carry a change made after the write, which the order, counting the answer as begun later, would lay the answer over.
The planner lays nothing of its own writes over an answer beyond that order: the adapter lays what
the tracker saved into its cache when Execute answers and holds its own saves over a list of the tracker's that still
lags, so each look and whole answer shows the planner's saves. Every answer laid, a look's included, also becomes what
a save's expectations are taken from; a whole read's issues take their place in one step as its board is held, so a
save judged while the whole read is taken in is judged on the board still held.
A planner start reads the adapter's `WholeBoard` view exactly once at its first board read, before the board's schema,
so an adapter that holds no cache fills it with that read and answers the schema from it. Any other call the adapter
answers `notLoaded` (its cache empty, as after a restart) is followed by one `WholeBoard` read that fills the cache and
is asked again once; calls that meet the empty cache together wait for one such read, and a second `notLoaded`, or one
to the fill itself, is refused as the adapter's fault. A start while the Porelo-Vault is locked shows no board, only the
vault's refusal, until the vault opens; the first poll or board read after that reads it. The planner writes and reads
no board content on disk: only held and queued saves remain in `outbox.json`, whose recovery reads the tracker before it
settles a save. A failed whole read of a board already held is retried after one minute, doubled with each consecutive
failure up to sixteen minutes; the board stays shown, marked unconfirmed, meanwhile.

## A save is judged by the tracker against what the person saw, and each command answered on its own

A save's commands become batches of the tracker's commands, each batch guarded by expectations: the version of each issue
it writes, as the person saw it, and that the issue is still on the board. The adapter checks every expectation of a
batch before its first write and refuses the batch as a conflict, naming the parts that changed, so a person's change
made since is never written over. An issue a save's work rule reads - a blocker, a parent, a story's issues - is no
expectation: the rule runs on those issues read fresh right before the write and refuses only when it is broken, since a
guard on every issue a rule reaches refused saves for changes that had nothing to do with them, even on a closed issue
whose item GitHub archived.
A batch is written in order as far as it goes, and once a command fails nothing more of it is sent. Commands on items of
their own go in batches of their own, so one conflict or refusal stops only the commands that depend on its item; all
batches of a save go in one call.
Each command is answered on its own: done, unchanged, written in part, failed before anything of it was written, a
conflict, not sent, or unknown. A call that broke after it may have been sent, or an answer that leaves a command out,
is unknown, never not sent: the items it names are read again by name and one found written is saved; any other the
outbox holds and looks up before it is sent again, and the next open of the project settles a command whose call was out at a stop from one read of the items it names.
A command that writes a comment besides its state - a closing reason, a readiness verdict, a stage, what a run took -
is guarded on the whole issue, so the same comment is not posted twice, and reads the issue's comments first: a comment
that already stands is not posted again, and one an earlier try left out is posted though the state stands already.
A new issue or story first looks among the issues the person saw for one an earlier try left unfinished - the same
scope, title and text, short of a planned value - and finishes that one; one written whole is the person's own repeat,
and a new one is made. A repository's labels are corrected with each call a batch of its own, since each label stands
alone.

## A save is one call to the adapter, and its answer is laid on the board

The planner never reads the whole board because the person did something, and never reads back after its own write. A
save is one `execute` of the tracker's adapter: the planner's commands become batches, each carrying as its expectation
the version of every issue it writes as the board held it, and a read happens before only where a rule needs issues the
board does not hold, as one read of those issues by name. The adapter compares each expectation with what the tracker
holds, writes, and answers each issue as it stands after its write; the planner lays that answer on the newest board it
holds, so a look that the planner held after the save was sent is never written over with older issues. A look whose
board the planner drops, since a save held a newer board while the look was answered, leaves the issues a save takes its
expectations from as they were, so a write is judged on the versions the board shows. The lag of a tracker's own lists
behind a write is the adapter's to carry, in its copy and its tokens, so the next look neither misses the write nor
reads the board whole for it. A plain move costs two requests at the tracker, the adapter's read of its target and its
write; a rule that needs issues the board does not hold costs a third.
An issue the save made is the one exception, as the batch contract allows: it is read by name once after the whole
batch, before its id is told, and that read is laid over whatever the answer gave of it, which may leave it out, show it
off the project although the save put it there, or give it as it stood at its create, before the batch hung its issues
under it; so the board holds it with its version as soon as the save answers, and a placed issue the project shows
without its column or fields yet is laid with those the save wrote, under the version the tracker gave, which holds none
of them. A write on that version expects every part but its place on the project, which no write but one of its column
or a field could undo; a write or rule that would guard its column or a field first reads the issue by name: one the
tracker now gives with the column and fields the save wrote, and every other part as held, is laid and the write judged
on it with every part guarded, while one still without them, or different in any part, refuses the write as changed, so
a person's change made meanwhile is never written over; a read older than the answer never replaces it. A create the
answer names nothing for is found by the parent its first issue took or the child its story gained. A read that fails
never fails the save, which stands at the tracker: its id is told as the board names it, from the repository the batch
made it in and the number its reference ends in, and the issue is named unread on the board. Each poll reads it by name
before its look until a read lays it on the project, since the tracker's change log may count the planner's own write as
told and never name it; a read that shows it off the project, or a whole list that lacks it, leaves it named, and a poll
that cannot read it a few times in a row answers the board with it named rather than failing. A create whose item stays
unnamed, or whose id cannot be told as the board names it, answers PartlySaved, so the caller reads the board again
rather than making it twice.
The board answered tells the person when the tracker last confirmed it and, while a look fails, why and when the
planner looks again: a rate limit keeps the board and is waited out from the moment it was told, for the poll and every
look, while what the person asks for, a reload or a start, is asked at once.

## A move is queued at once and saved in turn

A person's batch of moves and an agent's are taken into the project's queue as soon as their names, rules, preview
digest and confirmations are judged against the board as it stands, and answered as queued; nothing waits for the
tracker. The queue is the project's outbox, and one worker per project, started with the project and ended with its
retire, has each group run on a thread of its own, a few at a time, whether a window is open or not. A group waits for
every earlier save that writes what it writes or reads, and for an earlier one of the same window that writes an item
it was judged on; so a move the tracker does not answer holds up only those that touch the same. The tracker still
makes one call for a board at a time, and the saves that are ready when it ends go out together in the next, up to
four, each judged and answered alone. One that makes an item and a stage's result go alone, and no two share a call of
which one writes what the other writes or its rules read. A save put back after a failed try or a rate limit keeps
every later one of its window behind it until it ended. A restart resumes them from the outbox. A confirmed batch stops the runs at
work over what it moves before it is queued, so the window learns them in the answer. Each save is judged by the
tracker on the versions its caller saw, or, for an item an earlier pending save of the same window writes, on the
version that save left as the board held it after its write,
so a person's own moves never refuse one another while a change by anyone else is still refused; a version that may
carry another writer's change is no ground for this. The board carries the saves not yet ended as `pendingSaves`; one
written leaves them, and one refused or held moves to `heldSaves`. The outbox keeps the newest 1000 groups written
whole with the revision each left, so an agent, which follows no changes stream, reads how its save ended by its id.
A batch that passes issues through states is still written step by step on the call, since each step is judged on
the board the steps before it leave.

## A save ends in one of six ways

Each command of a save ends on its own, and the outbox keeps how, whoever made the save:

- **Saved**: it stands at the tracker.
- **Refused**: nothing of it was written and its caller is told the reason. It leaves the saves that wait, and what it
  would have written can be read by its id for as long as the outbox keeps ended saves. A queued
  save of a window that is refused is held for the person; one a task queued is not, and the task reads the refusal
  by the save's id.
- **Not sent**: the tracker limited its calls, or the project stayed busy. It keeps its place over a restart and is
  sent again by the planner once the tracker's own wait has passed, a day at the longest, and only what is missing of
  it.
- **Unknown**: the tracker did not say whether it stands, or still shows a move's old state after a fresh read by name.
  It is never sent again unseen. The planner looks by itself, on a read begun once the call's limit as set and the
  tracker's lag have passed, since a call goes on in the adapter after its line broke: what stands is saved, what is
  missing is sent once more, and a created issue without its place, state or links gets only those. A created issue is
  found by its exact title and text, a comment by its exact text under its issue, each made since the save began. Where
  several match, or the adapter looked the write up to the end and could not tell, it is held with the matches named.
- **Needless**: the board shows it already, or a later change replaced it. It leaves and writes nothing.
- **Held**: no look can settle it, or no caller waits for its answer, so a person decides.

A save's commands fall together only where one cannot stand without another: an item's later change, a story's after
its issues, a blocker's removal after the move that ended it. Every other command is written though one beside it was
refused, so one move the tracker refuses keeps no other unsaved. Failures of one call over many commands are kept as
one try, with each command's outcome. How a save ended is written to the file together with its last command's end, so
there is no moment in which a save the planner took is told as one it never had. Ended saves make room for new ones,
never a save that waits nor what it stands on.

A failure nobody foresaw is kept with its class alone; its words, which may name a path or what the save carried, stand
once in the log with the save's id and are told to no window.

A store that writes a save under its own lock, whole or not at all, knows only saved, refused and needless, and keeps
no outbox: how its saves ended is told until the planner stops.

## A run's refused save is saved again by its run

A task's end that the tracker refused before anything of it was written stays with the run that made it and is listed
among the held saves as settled by its maker. The tracker does not send it again (`SaveSettledByMaker`): only the run
knows what the save stands for, and a tracker that asked it would call the planner. The run says in its work which of
these saves it takes again (`resavable`), and `resaveWork` has it save the end anew against the board as it stands. It
notes the new save in the work record before it sends it, so a repeat after a stop writes nothing twice, and drops the
old save through the tracker afterwards. A halted run takes none again; its Stop or Start decides.

## The stream tells the board first and the runs after it

The tracker tells its board, its reasons and its held saves without asking the planner, and the planner tells its runs
in an event of its own with the revision they were read at. After each event that names a new revision a `work` with the
same one follows, also when no run changed or the work record cannot be read. A window joins the two by that revision:
between them it shows the board with the runs of before, starts no work and shows no fault. So a work record that cannot
be read never keeps a board from the window.

## The tracker never asks the planner

The planner may call the tracker, the tracker never the planner: it asks for no run, plan or task, neither directly nor
through an interface the planner fills. It tells one listener that a project opened or left, that saves ended, that a
board was read and whether a window follows, in their order for each project, on a thread no save, read or close waits
for; what the listener throws is logged. The runs then read the ended saves from the queue and answer them, so a hand
move or a change of the worker at an issue a task works on is saved, and the run asks the person afterwards.

Each side guards its own files: `saves.lock` the outbox and its keys, `work.lock` the runs and plans. A second planner
on the same state folder is refused by the first. A save a run settles itself that a stop left in the outbox is held
back, without a place in the order, until the runs are open and say whether it goes on; a person's save of the same
issue goes ahead of it.

`sides.txt` gives every class its side, and a test refuses a use against the direction, an interface of the tracker the
planner fills, and a wiring that hands the tracker what reaches the planner. Another test drives every operation the
description tags `tracker` with no class of the planner to be found.

## A tracker that cannot keep a save says whether it stands

When the tracker's own files cannot be written, a save is refused as `SavesUnavailable` with `nothingSaved`: true only
when nothing of the call was written to the tracker nor will be, so it may be sent again at once. It is false when the
save may stand in the outbox though its write was not confirmed, and the caller then reads the save's state first.

## A caller's key makes a save once

A caller whose answer was lost cannot tell a save that stands from one that never came, and a create or a comment has
no version that would refuse the second one. So a caller may give a save a key of its own, `requestKey`, in the body.
The planner holds the key around the whole call, not with one group of the outbox: one call may hand over several
groups, and each is judged and named anew on every try, so only the request as sent is the same twice. The key is
taken out of the body before the operation reads it, and is written into no issue.

The key stands on disk before anything is judged, and names each group before the outbox takes it. After a stop a key
without a group is known to have sent nothing and its call is made; one with a group is never made again, and its caller
reads the save's state by the key. Where no group tells how a part of the call ended, as between two stages of a move,
the key says that the answer tells it, and after a stop without an answer the planner says that it cannot tell. A
refusal that wrote nothing frees its key, since its cause may pass; every other answer is kept and given again as it
was. Another task's key is refused like other content, so no task reads the answer of another. A key's file that cannot
be read keeps the project shut: passing it over would write its save twice.

A save not found is told in three ways, since only one of them allows sending it again: it never came, it was kept
and has left, or the planner cannot tell. For the second the planner remembers a short digest of each name it let go.

## A plan's events are committed by the work record or by their own forced line

A plan's events must survive a crash of the planner, the machine or the disk at any step, never twice. Two
transactional files would need a protocol between them; instead each change has one commit point. A change of a run
already replaces the work record whole and forces it, so its events ride in that record as pending and are appended
to the log afterwards; a change of the plan alone has no record write, so its forced line is its commit. Revisions are
given under the work record's lock right before the write, since the record's writers do not share one lock across
their whole work and two would otherwise take the same revision. A force is kept only where a crash test turns red
without it: the segment's data, a new segment's name, the plan's file, the record, and the plan's name before a segment
is dropped, so that a plan that caught up late is never left behind its log. A drop removes one segment a call, so that
the next drop's force makes each delete stand before the next: a file system that orders unforced deletes freely then
leaves no gap. A change of the plan alone is refused while the record's last write failed, since that write may stand
with events whose revisions the change would take again.


## The plan is computed from its events, by one fold in the core

A plan's file and every read of it are the same fold over its events, plain Java in the core, so what is written and
what is read never disagree and a reader can replay the log. The events of a run's change are found by comparing the
work record before and after each write, in one place around the record, rather than by a writer in each flow: every
start, end, stop, gate wait, landing, attention and save is then written however the flow that made it was reached,
and a new flow writes its events without being taught to. The maker is given by the call the write is made in.
Placements stand behind one small interface, so the scheduler replaces today's offer order without touching the runs.
A plan's event that cannot be numbered while the plan is unavailable stays in the work record, unnumbered, and the
board's write goes on: the plan is a view of the work, and a fault in it never stops the work it shows; the next open
of a sound plan numbers and appends it, so none is lost.


## The plan places issues on agents' lanes, not groups per repository

One agent is responsible for each repository, and one agent often holds several. A lane per repository planned that
agent on all of its repositories at once, so a story looked done hours before the agent could build it; and a group of
all of a story's issues in a repository hid which issue a sub-agent works and when. The plan therefore places each
issue as a group of its own on the lane of the agent the work rules' `plan.owners` name for its repository, with a row
for the agent and one per sub-agent. Porelo's task still works one story's issues in one repository, so a lane's rows
work only the issues of the task its agent runs, and its tasks follow one another. A repository no agent is named for
keeps a lane of its own, so a project without owners places as before. A sub-agent takes a tenth longer than the agent
itself, a figure not yet measured. A plan keeps the owners it started with, so a change of the rules mid-plan moves no
lane.


## A plan keeps the person's limits beside those in force

A plan's assistant may lower the WIP limit and a lane's sub-agents and raise them again, but never above what the person
set. One value for both would lose the person's with the assistant's first change, and nothing could then say how high
the next one may go. The plan therefore keeps two values: the person's, which only the person changes, and the one in
force, which every reader takes. A value the person sets becomes both, so the person never has to look for what the
assistant did before.

What is left of an issue and a blocker the assistant adds stay in the plan and are never written on the tracker. They are
its judgment of one plan at one time; the tracker's estimate is what the work is later measured against, and its
blockers hold in every plan and for every person.


## A split makes each issue by a save of its own, under an id kept before

A split of a story could be one save of all its issues. A tracker writes such a save one issue after the other, so a
stop or a lost answer in the middle would leave a save of which nobody knows which issues stand, and one bad title would
stop the rest. Each issue is therefore a save of its own, and the work record holds the id of each before the first one
is sent. The queue can be asked by that id what became of it, so an issue is made again only where the queue surely
never took it. The ids are made so that each tells by itself that it is a split's: the plan's log tells such an issue by
the split's own event, and a reader of the ended saves must not tell it again, however long ago the split was.

The person's bound counts what the tracker took, not what was asked. An issue that was refused, or whose save the person
dropped, costs the assistant nothing. The count is folded from the splits' events alone, so it stands as long as the
plan does and never mixes with issues of the person. While a split is open no other one of the plan is judged, so what
it may still use needs no account of its own.


## A plan's scope is a list of issues with their stories

A plan consists only of issues or sub-issues, whether in a story or not, so its scope is one ordered list of its
issues, each with its story or none, and the person's order of the plan is an order of its issues (`issueOrder`): an
issue of one story may stand between two issues of another, and a step takes the place of its issue. Groups,
baselines and forecasts stay per story: a story's issue is placed as `<story>:<issue>`, and an issue of no story owns
its group `<issue>` with its own baseline and planned end, as a story does; the plan's answer names the story's ends
by `story` and an issue of no story's by `issue`. Keying them per issue would change every reader of the groups and
the window's picture at once, for no change in what is placed. A plan file whose scope still names stories by their
ids is brought to no newer form: it is refused, and the plan is unavailable with the reason in the log.


## A Start on a story enters no plan; plans start from their drafts, several per project, one folder each

A plan that every Start joined while it ran put unrelated work under one set of bounds, one forecast and one end, so the
person could neither end one piece of work nor see what one Start cost; a plan that each Start made put every Start's
tasks under a plan's lanes and WIP limit the person never chose. A Start on a story therefore makes no plan and joins
none: its run names no plan and its tasks start free of every plan. A plan starts only from the release of its draft,
which names the plan its runs belong to, and the plans of one project run side by side. Each plan keeps its file and
its log in a folder of its own, `plans/<plan id>/`, so a plan is ended, read back or dropped without touching another,
and the work record carries each plan's pending events apart, numbered and committed by that plan's log. A plan places
only its own groups, so its lanes are busy only with its own work: two plans of one project may start tasks on one
repository at the same time. The runs stay kept by their story, an issue of no story's by its own id, one run each,
until one story can run in two plans; only then are they kept by plan as well. Nothing is kept compatible with the one
plan a project kept before: it is deleted at the start. A run that names no plan is an ordinary run, with the
homeserver or without it, and is kept as it is.

## Plans need the Matrix homeserver itself, not a kind of installation

The agents of a plan write to each other through the Matrix homeserver, so a plan without it starts work its agents
cannot settle among themselves. The kind of an installation says nothing about it: a machine may have the forge or the
VM pool alone. The planner therefore reads the state of that one feature and nothing else of Porelo's answer, and a
homeserver Porelo cannot judge is unreadable, never missing, so the person is not sent to install what is there.

## A draft is a plan in state DRAFT, released by the start of a plan of its own

A plan can be drafted from chosen issues before any work starts, so a draft is a plan record of its own in state
DRAFT with an id of its own, not a second kind of record: one journal per plan holds its draft's events and, after the
release, its running plan's, and one fold computes both. Each DRAFT_CHANGED names the draft's whole scope, so a fold
never has to know which change took an issue out. A scope entry is the issue and its story or none, nothing else: a
dependency outside the draft is settled by taking it in or leaving the issue out, never by a wait, so an issue the
plan starts never waits on work no plan holds. The release is one
PLAN_STARTED under the draft's own id that names its whole scope, never a SCOPE_CHANGED, so no draft joins a running
plan; only the issues a split makes do, as the next section says. The running plans are only read, for the check that
names an issue one of them holds, which the person can only settle by leaving it out. A release is refused while a check
is open, by a value that names the checks rather than by an exception, so the caller answers each check. Without the
homeserver every plan route is refused by the installation's own check, so the release adds none of its own.

## The issues a split makes join the running plan, and no others do

A split divides work the person already released, so its new issues belong to the plan that works their story: left
outside, the plan would end with a part of its work undone. An issue made in any other way is work nobody released, so
it stays outside the scope even in a story of the plan. The join is one SCOPE_CHANGED that names the story's issues
whole, since the event replaces them, written with the run's held back issues and the placements they give in one write
of the work record, so no reader sees an issue in the scope that no run works. The field `Plan` is written before it, as
at a release, and the join stands in the note of the marks until that write: what a stop cut off is finished before any
mark is cleared, else a planner's start would free the issues for another planner. A read of the board that misses a new
issue leaves the join for the next look. Where the plan ended or the run was stopped or halted meanwhile, the marks are
cleared and the issues stay in the backlog state outside the plan, since a plan that starts nothing must hold nothing.

## A draft's answer carries its plan, placed at each read

The person drafts to see the plan before it runs, so the draft's answer holds the plan itself, its placements included,
and not a second request: the checks and the picture are then judged on one board, and no window shows the checks of one
revision beside the picture of another. The planner places it, with the start a release would write and the running
plan's scheduler, because a window that placed it would promise a picture the release does not keep. It is computed at
each answer and never kept: the board changes under a draft, and a kept placement would need an event for a change
nobody made. An open check stops no placement, since the person settles the checks while looking at the picture. A
reader that needs the checks alone asks for `placements=false`, as a plan is read.

## A new draft is made by POST, and a release orders its stories one by one

A new draft is made by `POST /projects/{project}/plans`, which answers the id the planner made for it, and not by a
`PUT` on an id the caller chose: every plan's id is made by the planner, so two windows never draft under one id and a
stale `PUT` on a draft deleted meanwhile is refused as NoPlan rather than making a new one. A draft is deleted by one
PLAN_ENDED with the reason DRAFT_DELETED, since a plan's log only grows; no path answers it after, so it is listed
nowhere. A release first starts the plan by one event, then orders each story through the same order the person's
Start takes, naming the released plan, so a refusal of one story leaves the others running and the release itself is
never undone. Each run ordered into the plan writes one RUN_ORDERED with the run, in the same write, and each refusal
one RUN_ORDERED of its own; together with the runs that name the plan they say which stories a stop cut off, so the next
opening of the project orders each of those once. An issue of no story is ordered the same
way, as a run of its own.

## A plan's new tasks share a chat, and a reader of unreviewed work is not in it

The tasks of a plan agree with each other on what they deliver, so the start of each new task of a plan names the plan's
chat, `plan-<plan id>`, and its order's text names the same chat; one rule decides both. A reader of landed work is in
the chat as any new task is. A reader at another task's waiting push or at a pull request is not, and its order says
nothing of a chat: nobody has reviewed what it reads, so none of it may reach a room or another agent. The same holds
for a rework that goes on in its issue's open pull request as a new task, as long as it goes on there. A task started
again names no chat, since Porelo puts only a new task into one. The chat follows the run's plan: a start from the board
on a story of an ended plan is in no plan and names none, and no task moves from one chat to another.

A start whose chat Porelo does not grant is never made without it: the tasks would work beside each other unseen. A
chat out of reach for now waits with Porelo's words and is tried again, and any other failure asks the person. A plan's
id too long for a chat's name is refused at the start and never cut, since a cut name may be another plan's chat.
Without the homeserver nothing of a plan starts.

## A running plan reworks a blocking reading by itself

A person releases a plan to run without them, with the reading rounds they allow, so a reading with blocking findings
leads to its rework without a question while rounds are left. Asking each time made a plan stand still at its first such
reading until somebody came. The limit bounds what the plan spends alone: after the last round the person decides, as
they do when the findings cannot be read, since nothing would guide the rework; only an answer whose findings blocks may
disagree on what blocks is read once more first, since one of them may have hidden a blocking finding. Work outside a
running plan has no release that allowed this, so there the person is asked at each blocking reading.

## A rework is decided by the issue's pull request, not by the task

An issue sent back after its build goes on in the task that built it while that task's pull request is open, and starts
as a new task from the default branch once it is merged. A new task beside an open pull request opened a second one for
the same issue, from a default branch that lacks the work to correct; the same task after the merge would push to a
branch nobody merges again. What decides is Porelo's answer right before the Start, not what the planner read earlier,
since a pull request may be merged between the two, so no answer is kept.

The last build is kept for the issue and outside its run, as a run is replaced by the next order and its places are
cleared when the issue reaches Review, which is where a person sends it back from. Where the pull request was closed
unmerged, or nobody can tell what became of it, a new start could repeat work or throw it away, so the person decides by
starting it.

While the pull request is open and the task that built it is gone, or somebody else's commit stands on the branch, a new
task goes on in the same pull request from the branch as it stands at the forge: no second pull request stands beside
it, no commit is lost and the person has nothing to settle. Whether a pull request that cannot be read by its task is
still open is left to Porelo's Start, which refuses one that has ended, so the planner never guesses it.

An issue of the plan that only a blocker or a wait holds back does not refuse its story's order: it waits in the run and
starts in it, since a person releases a plan once and nobody is there to order the rest of it later. A person's Start
that names a blocked issue is still refused, as the person is there to choose again. In a plan the blocker frees the
issue once it counts as built, not at the end of its building as on a board without a plan: its reading may still send
it back, and nobody would be there to stop the work built on it. The issue's `Plan` field decides which of the two
holds, so every save is judged by the board alone, a person's and an agent's too, and by a planner on another computer
alike. The run keeps what each issue waited for, since the board no longer says it once the link is gone and the plan's
log names the plan's own issues alone, never a blocker outside it.

## A plan's release gives an issue and its blocker to one task

Where an issue of a released plan is blocked only by issues of the same story and repository that start with it, one
task works them all. One agent then goes on from each to the next in the workspace it has, where a second task would
wait for a review and start from what was merged. It means that an issue is built on a blocker nobody has read yet,
which belongs to the work of one agent: a finding on the blocker is met by its rework, and a task that fails leaves all
of its issues to the person. The task's order says which issue comes after which, since the agent may hand issues to
sub-agents that work side by side. A blocker outside the task holds the issue as before, and a cycle never enters a
task, as it has no issue to begin with. A Start from the board gives no blocked issue to a task, since the person is
there to choose. An offer whose issue got a new blocker after the release is void rather than started, because its task
would not know of that order.

## A plan has one stock of keys, and it ends with the plan

A person releases a plan once, so its keys are certified once: every run of a plan draws its tasks' keys from one stock,
`planner/<plan>`, and never from one of its own. A stock for each run made each story wait for a press of its own, so a
released plan did not run by itself. The plan's end ends the stock, whoever or whatever ends the plan; a story that ends,
is stopped or is ordered anew ends nothing of it, since the plan's other stories draw on. Two plans never share a stock,
and a Start from the board, which joins no plan, keeps `planner/<run>`.

Nothing of an ended plan starts, no new work, no rework and no reading, though its running tasks go on: a start would
need a key of a stock that is gone, and the person would be asked for keys of a plan they ended. Work wanted after the
end is a Start from the board or a new plan, which takes over a story of the ended plan: what that plan left waiting, a
reading or a wait for a key, keeps no such start back. A Start sent before the end and not answered is looked for by its
key and never sent again. A plan whose files, or whose installation, cannot be read is not known to have ended, so its
stock stays and its runs keep waiting for it; ending keys on a guess would stop a plan that runs. Nothing of it starts
meanwhile either, since nobody can tell its lanes, its bound or its end.

The release starts the plan first and the keys are certified after it, since only then the runs and their count stand. A
window closed in between leaves a running plan without keys, which waits for one press for the plan.

A plan is released by one sentence as Start work from the board is, and the window signs exactly its values: the plan,
at most how many tasks, until when, and in which repositories; the bound on tokens stands in the sentence too, but the
planner holds it and the window does not sign it. The number proposed counts the first tasks, the first tasks held
back, one reading and, for each further round, a rework and a reading of each issue an agent works, and the starts of
the plan's deputy and of its assistant, as the draft names them; a reserve added after the order to what the planner
wanted would be a number the person never read. A plan whose released tasks all started asks once, for the whole plan;
that release names the unused keys the stock holds after the press, the keys left among them, since the window tops a
stock up to the number it signs and refuses a count that differs from the release's tasks.

Start work from the board releases its own stock by one sentence, which says which story's or issue's work may start at
most how many tasks, until when and in which repositories; the window signs exactly those values, whatever the planner
reads after the press. The number is the first tasks and, where the work rules let a reading follow the working state,
one reading and, for each further round, a rework and a reading of each open issue an agent works, held back ones
included; the person may change it from 1 to 1000. A number added after the order to what the planner wanted would be
one the person never read. The end is proposed from the minutes left of the story, and at least 8 hours from now: those
minutes are the building's alone, and the readings and reworks after it need keys that still hold. The planner
keeps the end of the latest release it saw with each run, so a run whose released tasks all started is told from one
never released, also after a restart.

## A key that is not released for an offer keeps the offer waiting, and the planner judges that before the take

Porelo starts a task from a stock only with a key whose release names the task's repository, or the whole project for a
task that reads every repository, and refuses it otherwise as `NotReleased`. That refusal is a wait, not an end: the
person can release the repository, and the offer must start then without being pressed again. The planner reads each
key's release from `StockLeft` and judges before it takes an offer's issues whether a key left fits, since a stock with
keys for other repositories is not empty, and a take followed by a refusal and a give-back at each pass would move the
issues back and forth on the board. A key without a release fits every repository, and a count Porelo did not give
proves nothing, so a planner beside a Porelo that names no release starts as before; a Start such a Porelo refuses as
`NotReleased` waits while the stock reads as it did before the refusal, since nothing else tells the planner of a
release. The two waits for a key, none left and none released, replace each other when the cause changes, and an ended
plan asks for neither. What a release has to name stands beside the keys a stock wants, by repository, so the person can
release a plan, a story or an issue in one sentence: the repositories of the offers that wait and of the open issues an
agent works are known at the release; an issue added later in another repository waits for one press for that
repository.

## The board names a repository as the forge does, Porelo by its key

Porelo knows a repository by its key in `project.yml`, the project's own one by the project's name, and compares a
key's release by that word alone. The board keeps the name at the forge, which the tracker's issues carry and a person
reads there, and which may be the key of another repository. So the planner turns the name into the key where it starts
a task or answers what a release has to name, and a release's key into the name where it reads a stock. A name or key
the project does not know is never guessed: its start is refused and nothing is sent, a release's unknown key lets no
task start, and an answer leaves out what the release has to name.

## A plan's usage bound counts what is not known as reached

A plan runs while nobody watches, so its usage bound holds without the person: the planner sums the tokens Porelo
records for the plan's own tasks before each pass and starts nothing more of the plan once the bound is reached. A sum
it cannot read counts as reached, since a plan that goes on unseen spends without end, and stopping costs the person
one look. A request without a count, as one that broke off, is no such sum: Porelo never counts it later, so it would
stop the plan for good and no higher bound would help. It is taken as the average counted request of the plan's tasks,
rounded up, so each further one raises the sum and the bound still ends the plan; the sum shown holds that estimate.
Where none of the requests made was counted, there is no average and the bound counts as reached. The sum is each
plan's own and never the project's, so a plan at its bound stops no other. Only the person raises a bound. A task at
work is never stopped for it, since its work so far would be lost; the plan may therefore end above its bound by what
its running tasks still use. An offer the person presses for inside the plan waits at the bound too, since otherwise
the total the person set would not hold; the person raises the bound or ends the plan, and a press on an offer of no
plan starts as before. A Start sent before the bound and not answered is looked for by its
key and never sent again while the bound is reached.

## A story's runs are kept by story and plan

A released plan's issue starts beside the task of no plan that works another issue of its story, and that task's run
stays as it is, so the work record keeps a run under its story for a run of no plan and under its story and plan for a
run of a plan. The map and the run keep their stored form, and an older record's run of a plan is read under its new
key. A list of runs per story would change the stored form and every reader for the same result; a plan carried on
each offer of one run per story would change the task's run and split its stop, halt and save between two plans. A
running plan holds its stories until it ends, so a second plan or a Start of no plan never replaces its run; a run of
an ended plan is dropped by the next order of its story once nothing of it is at work, and no history of old runs is
kept.

## Plan throughput is frozen from ordinary finished rounds

A plan's PLAN_STARTED carries its calibration: factor, source, usable story count and distinct plan count. A change
of measurement alone writes no event. A running plan keeps that calibration; a draft and its release use the
measurement available then. The scheduler scales whole estimates and p80 figures before placement, leaving a
person's remaining figures alone.

Each ordinary finished story or issue of no story contributes its reached span divided by its first planned span,
both from joining, multiplied by its plan's factor. Multiplication preserves a calibrated round's throughput rather
than undoing it in the next round. At least three finite, positive samples of duration model 1 give the median,
clamped to 0.1 through 10 as a fixed guard. Before that the factor is 1, source NONE. Temporary analysis, marked by
analysisOf in the start change, and results of another model contribute none.

The first forecast end is frozen even within the usual one-minute suppression window. The first time all issues
stand in review or later or are closed is committed as REVIEW_REACHED, never cleared by rework. Calibration and the
difference between reached and planned are API figures; the plan picture does not draw them.

Project-level results are keyed by plan id in plan-results.jsonl beside plans/, independent of each plan's folder
and journal retention. The ending write and journal recovery keep a missing result, except for DRAFT_DELETED.
Writes hold the project's work-record lock and atomically replace a forced, owner-only file with the latest 50
results by end time and id. Reading every line fails closed on malformed data. Old snapshots without measurement
fields keep uncalibrated estimates and no invented first promise.

## A task acts on a plan by its offer, not by its name

Which plan a calling task belongs to and what it may decide there, the planner reads from its own offer, found by the
key under which Porelo lists the task. A certificate proves only the task's name, and a later task may bear the name of
an ended one. So Porelo is asked at each such call, and a list that cannot be read refuses the call. The right
`decide` is the planner's own and is judged by the planner alone, since what a plan's deputy may answer is known only
where the plan is kept. Whether the task may call the operation at all is Porelo's to say and is asked apart.

## Porelo says which operations a task may call

What a task was granted stands in Porelo's record and in the project's file, so the planner keeps no copy and asks at
each call, with the check of the signature. It names the operation itself, from its own description, since a name the
task sent could be another than the one that is served. A path that could be read as two operations is refused rather
than put right. An older Porelo drops a member it does not know and answers for the signature alone, which reads as a
yes; so its contract's version is asked before each call, and not once at the start, as Porelo may be replaced while
the planner runs. The cost is one more short call over the socket for each call of a task. The two are
separate calls, so a Porelo replaced between them by an older one answers the second for the signature alone; that
moment is accepted, since only an administrator of the computer can replace Porelo.

## Each plan has a deputy of its own, and the planner alone keeps it

A plan's deputy answers for that plan alone; one deputy of the whole account would fall silent for all of them at once.
The planner starts and replaces it, as it alone knows which plans run and who called. Its task is known by its key
alone, since a later task may bear an ended one's name, and it stands in the work record beside the runs and in none of
them, as it works no issue and takes no lane.

The person switches it on for each plan, at the release or later, and it is off until then. It decides in the person's
place, so no update and no work rule alone may begin that, and no task may. The plan never waits for it: a deputy that
cannot start would otherwise stop work the person could watch over, and what it would have answered waits for the
person. So its state is a word of its own beside the plan and no reason for which the plan is held.

A deputy that is asked to stop has no rights from that moment, and the next one starts only when Porelo confirms the
end, so two never decide for one plan. A plan rather has none for an interval than two. When it ran and what
it did is written as it happens and not read back from the plan's events, of which the first ones may be gone.

## The planner sees only that a plan's assistant calls

When an assistant looks at its whole plan stands in the order it is started with, and it alone keeps those times. The
planner enforces none of them and counts none: a time kept twice would be judged by two clocks, and an assistant that
looks late harms nothing, as no plan waits for it. The planner sees only that it calls, since one that hangs answers
nobody, and replaces it then.

Its key names what it is and for which plan, so a task that was replaced or has ended is still known as an assistant
without a list of all that ever ran. Its certificate holds past its end, and so does the refusal of its writes.

## A plan's watch counts only the silence the planner saw

A task is named as stalled only for time in which the planner followed Porelo's list without a gap. Porelo gives no
time for a held item or a landing, so the planner times each change as it sees it; after its own start, a suspend or a
lost connection it cannot tell silence from a sign it missed. The clock then begins anew, so a stalled task is named
later rather than a working one wrongly. A task that waits for the person or for Porelo is not silent, and its clock
begins anew when the wait ends.

Refused starts are counted in the work record as the run is written, since a refusal is read again at each pass and
after each restart. The watch itself is computed at each read and kept nowhere.

## A deputy reports a task, and the planner stops it

A plan's deputy holds no right to stop a task. It reports one, and the planner stops it only for what it can confirm
itself, so a deputy that reads a task wrongly, or is talked into it by what a task wrote, stops no healthy work. A broken
work rule is the exception: the planner knows that the rule exists and not whether it was broken. For that, the stops of
one plan within an hour are bounded, and every report past the bound leaves the task at work and asks the person.

Each stop also asks the person, and the deputy cannot answer it, since it would otherwise judge its own report. The stop
is written to the work record before Porelo is asked, so two reports at once never pass the bound together and a stop cut
off by a restart is neither lost nor counted twice.

## A role names its tasks' tools, and Porelo judges them

A role's tools stand in the work rules in the form of a release in the project's file, so a person learns one form. The
planner checks that form alone: reading a pattern or the release a second time here could answer otherwise than Porelo
does at the start. A role that names no tools gives none, since the project's whole release would be the widest grant
for the role that says least. Whether the project releases them is asked before anything is written, for the readings and
reworks too, since a plan runs while nobody watches and would else stop at its first reading. No answer is refused as
not judged, never taken as a yes.

## A deputy holds, stops and repeats within a bound, and acts per plan

A plan's deputy keeps a plan going while the person is away: it has done again what failed for a passing cause, and
leaves the rest. It never decides what the person decides: a move to a finished state, a story's state, a used up
round, a question of Porelo's, or what a person stopped, moved or took in hand. Each repetition is bounded per issue
and plan by the work rules, since a task that fails each time would otherwise start without end, and the counts are
kept in the work record, as the plan's log is trimmed. Its answers are written to the record alone and start nothing:
the plan places the work as it places any other, so its holds and bounds stay in force.

## The planner traces every call and exports only to a local collector

Each call, poll, save and pass of a loop is a span, with the calls to the tracker's adapter, porelod, git and the token
helper under it. They leave over OTLP to a collector on this computer, or to the one OTEL_EXPORTER_OTLP_ENDPOINT names.
With nothing said the planner looks for a collector by one connection at its start and every 60 seconds, and is silent
until one answers; OTEL_SDK_DISABLED switches it off or on. The adapter is started with the same two variables, judged
by the planner's own rule, so what is off for the planner is off for it. An address with a user, a query or a fragment
may hold a key: it is refused, never repeated and never handed on. Git, Porelo's token helper and systemctl get no
setting of the collector, neither address nor header. Where one named an address, a good one included, the token
helper's own telemetry is switched off, since it would otherwise send to the default address.

While nothing is sent a call is given its trace and span id alone, which its log lines carry, and is not observed: an
observation nobody takes would slow every call. Its duration is therefore measured only while the planner sends.
Nor is a caller's trace handed on to the adapter and porelod then: the planner's span would be a parent nobody ever
receives.

A call over the person's socket goes on with the trace it names. A task chooses what it sends, so its call begins a
trace of its own that is only linked, by the two ids alone. Work no call waits for begins a trace of its own as well.

Only the keys and measures of the one list all of Porelo's parts share leave: a filter around the exporters drops every
other one, the words of a failure and whatever a link carries, since a span's processor can take nothing off a span. A
log line leaves as its fixed template, without its values, which may repeat a tracker's or git's words.

The parts of Spring Boot's support that send are the planner's own beans, which Spring does not close: the SDK's
shutdown waits for a collector that does not answer, so the stop sends what is left for at most half a second. The
measures leave on a thread of their own for the same reason, since Spring closes their registry whatever the bean says.

The caller waits for no span: a stream's ends when the stream is open, and a followed list of porelod's with its first
answer.
