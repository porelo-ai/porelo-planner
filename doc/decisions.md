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
| Work | [A reported idea is saved once per task and report number, not per read](#a-reported-idea-is-saved-once-per-task-and-report-number-not-per-read) |
| Work | [A story is the sum of its issues](#a-story-is-the-sum-of-its-issues) |
| Build | [The planner is built for Linux alone](#the-planner-is-built-for-linux-alone) |
| Work | [A move is saved at once, warned where it can do harm](#a-move-is-saved-at-once-warned-where-it-can-do-harm) |
| Screen | [A store's text is shown in its own format, never reaching out](#a-stores-text-is-shown-in-its-own-format-never-reaching-out) |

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
reachable machine, and on Windows or a Mac there is no such machine at all. Only a discussion task reads the
project's repositories as one tree, since an agent needs one.

## The store owns the checks and records of its stories and issues

The checks of stories and issues belong to the store that keeps them; a store kept in an outside tool checks as that
tool does. Recording an issue's stages belongs to the
store too. The velocity does not: `core` computes it from Porelo's own record of each task over the issues the store
answers, so every store has it alike. Every repository's issues are checked against the project's one workflow. The planner reads no issue
prefixes from `project.yml`: a tracker names an issue by its own reference, and the window hands a task its issues
and phase as parameters of Start.

## The planning screen is a building block of the window

The window hosts building blocks by one contract and knows none by its function. The planning screen implements that
contract, so planning changes without a change of the window, and a window without planning carries nothing of it.

The place of a page is the block's own text: the window keeps it and never reads it. It starts with a version, and a
text of another version opens the board, so a saved place never stops a start.

The screen keeps its own structured place, boards and start steps; only its edge speaks the contract. A vault unlock
and a forge token are asked of the window for this computer's planner alone, since the vault asked is this computer's.

The block starts the planned tasks through the window's general task functions and keeps in the window's store what it
handed to Start. An offer is on disk before Start is asked, and a store that does not keep it, or whose kept starts
cannot be read, refuses the start: an offer started twice is two agents on one piece of work. A start that got no
answer stays pending; its task is found by the offer, its key, and never started again in that window.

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
- **A slow body holds a thread.** The planner reads a body of up to 1048576 bytes before it checks a task's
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
task's signature - comes over porelod's Varlink socket, one connection per call, and a stream tells of a task's change. One interface
takes the place of a process per read and of parsing a command's output, and an answer that does not come is an error,
never an empty list. The socket is used only in a directory of the account alone, when it is no link and when its
listener runs as the account. The lent login stays with Porelo's executable, since no value of the vault crosses the
socket.

## Porelo holds unattended starts, the planner holds attended ones too

While Porelo lists a hold on the account's starts, such as the one after a restart of the host, the planner starts no
offer: unattended ones, which Porelo's own refusal would stop, and those the person pressed (With you, a discussion),
which Porelo's hold does not cover. It reads the holds before its first start and at each pass; an answer that names
none, cannot be read or holds a kind it does not know counts as a hold, and only an empty list says none. A kept offer
moves no issue, asks nobody and shows no refusal; the answer of its order says the start waits on the hold, so the
person sees why, and never a refusal left by an earlier look. The planner lifts no hold and says nothing of a
restart. The two rules lie together so that a person's restart of the host holds every start the planner makes, and
neither drifts from the other.

## A press lasts as long as the planner runs

A start the person pressed for (With you, a discussion) is kept in the planner's memory only, so that a restart never
starts a task ordered hours before, with nobody there. A press that waits when the planner ends is given up: the planner
gives back the keys its stock holds and tells in the order's answer that a waiting press ends with the restart and is
pressed for again. Offers the planner starts by itself, unattended ones, are kept in the run's record and go on.

## A reported idea is saved once per task and report number, not per read

The planner takes a discussion's idea from the reports its task makes, and saves one story per task name and report
number, so a read made again or after a restart makes nothing twice.

## A story is the sum of its issues

A story is only a convenient way not to move its issues one by one, and it stands for their sum. Its state, what a
Start or a move of it allows, and what holds for it are always computed from its issues; the planner keeps no state
of its own for an open story. An open story moves only through a Start, which moves its issues, or by hand to close
it or to reopen it once closed. A story is set Finished only once every issue of it stands in Review, Finished or Rejected, so a story is never
closed over open work; that move takes its issues that stand where the work rules' last work leads, and only those,
to Finished with it, and only a person sets it. A story moved to an open state takes no issue along. An issue move in a story
whose run has started is refused as `WorkRunning` unless the person confirms stopping that run.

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

## The adapter owns the board's copy; the planner keeps a picture, written by Apache Fory

The tracker's adapter alone owns the durable copy of a board: its file, its change tokens, the marks of the repositories'
issue lists, the lag after its own writes and the one gate for the tracker's rate limit. Four copies, a memory and a
file in each program, met writes, restarts, limits and failed calls, and each pair one of them did not handle fell back to
a whole read of the board; one owner leaves no pair. The planner holds its board in memory, and beside it the adapter's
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
waits longer than the adapter said. The store keeps `OwnSaves`: a sequence mark taken when a read or a save begins, so
an answer that began before a save is never laid over the save's answer. It also still lays the planner's own saves
over each answer of a look (`TrackerStore.listsHeld`) and over a whole answer: an item the planner saved stays as its
save left it while the answer shows an earlier version of it. That correction for a lagging list is the adapter's
now, and it carries a risk: when a person sets an item back to the very version the planner's save replaced, the board
keeps showing the planner's save until a later change of that item reaches it. It goes when `OwnSaves` is removed.
A read by name can lag too, as a replica answers a moment after a write: an answer that shows an item changed earlier
than the board holds it is kept out, and the board and the issues a save's expectations come from keep the newer
version, so an item's version never goes back and a write sent with it is not refused as changed. An answer, or a
whole list, that shows the item changed at the same time at a version the board held before is kept out too, but only
until two reads by name begun after the planner took the newer version, or one whole list begun after it, have shown
that same version: a person's change of a board field such as Status leaves the issue's time as it was, so a revert
there looks like a lagging answer, and it is then laid and the item no longer held over the lists. An item found gone
and shown again at the version it had is laid by the same rule. An answer that shows the item changed later is laid
whatever version it shows. A save's own answer is laid as that save left the item, unless a read begun after the save
answered the item already. Every answer laid, a look's included, also becomes what a save's expectations are taken
from, and an item held over a lagging list keeps the issue its read by name gave for them; a whole read's issues take
their place in one step as its board is held, so a save judged while the whole read is taken in is judged on the board
still held. The versions compared are
the ones the board shows, the tracker's own, so an edit no field of the board holds moves them too.
The one file the planner keeps of a tracked board is a picture, so a start shows the board at once, before the adapter
is asked: the items as shown with the tracker's versions, the time they were shown and the adapter's change token of
the board shown. The versions stand for the board the token names, so the window is shown the version a save of an
item unchanged since is judged by; a picture without a token, under files of another shape or with an item without a
version, as an older build wrote it, shows its items without versions and no token, so the next look reads whole. A start shows the picture, marked unconfirmed, and asks the adapter what changed since that token,
never for the whole board: a token the adapter cannot place is answered whole from its own copy. A save asks the adapter by name for each issue the board shows that no answer since the start
named, so a save right after a start needs no whole read, and one the adapter cannot answer is refused with its failure.
A poll's whole read of a board held that failed is not tried again before a wait of one minute, doubled with each
failure in a row up to sixteen; the board stays shown, marked unconfirmed, meanwhile. The picture lies in the planner's cache, a file the person alone may read and write, checked on every
read, and is never the truth: one the planner cannot read, or one written for another project or board, is dropped and
the board shown once the adapter answers. A start opens the project from the files its clone here last opened and shows
the picture before the git remote is asked. The picture holds a digest of what of the project's files shapes the board -
forge, project, workflow, work rules, repositories - not their commit; one under another shape is not shown.
Apache Fory writes it in its compatible mode, which reads a record by its components' names: a picture written before a
component was added or removed is still read, a missing component taking its record's default or refusing the picture,
so an upgrade keeps the board shown. The picture's format, `BoardCopies.FORMAT`, is raised by hand only where a picture
written before would be read into a wrong board; a test holds the digest of the records, so every change of them is that
decision. Measured in the native image as on the JVM: a record with a component moved, one removed and two added reads
the older file, and a component whose type changed is refused. Fory writes with its strings compressed, the picture's
records registered with it and its serializers made when the executable is built.
On a board of 1,388 items, measured in the native executable against the same copy written as strict JSON by Jackson,
a write took 25 ms against 59 ms (16 ms with the strings compressed), a read at start 18 to 22 ms against 57 to
74 ms (14 to 16 ms compressed), and the file 4.6 MB compressed against 5.4 MB. The price is 13 MB more executable, a
file no person can read, and a build that warns of Fory's use of `sun.misc.Unsafe`, which a later JDK may refuse;
the picture is then dropped and the board shown once the adapter answers, as with any picture the planner cannot read. Fory carries the Janino
compiler it builds its serializers with inside itself, so its separate jars are not linked.

## A save is judged by the tracker against what the person saw, and each command answered on its own

A save's commands become batches of the tracker's commands, each batch guarded by expectations: the version of each issue
it writes and of each issue its rule read, as the person saw them, and that the issue is still on the board. The adapter
checks every expectation of a batch before its first write and refuses the batch as a conflict, naming the parts that
changed, so a person's change made since is never written over; there is no read of the planner's own before or after.
A batch is written in order as far as it goes, and once a command fails nothing more of it is sent. Commands on items of
their own go in batches of their own, so one conflict or refusal stops only the commands that depend on its item; all
batches of a save go in one call.
Each command is answered on its own: done, unchanged, written in part, failed before anything of it was written, a
conflict, not sent, or unknown. A call that broke after it may have been sent, or an answer that leaves a command out,
is unknown, never not sent: the outbox holds an unknown command for the person and never sends it again unseen, and
the next open of the project settles a command whose call was out at a stop from one read of the items it names.
A command that writes a comment besides its state - a closing reason, a readiness verdict, a measured stage's figures -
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
retire, writes its groups one after another in the order taken, whether a window is open or not; a restart resumes
them from the outbox. A confirmed batch stops the runs at work over what it moves before it is queued, so the window
learns them in the answer. Each save is judged by the tracker on the versions its caller saw, or, for an item an
earlier pending save of the same window writes, on the version that save left as the board held it after its write,
so a person's own moves never refuse one another while a change by anyone else is still refused; a version that may
carry another writer's change is no ground for this. The board carries the saves not yet ended as `pendingSaves`; one
written leaves them, and one refused or held moves to `heldSaves`. The outbox keeps the newest 1000 groups written
whole with the revision each left, so an agent, which follows no changes stream, reads how its save ended by its id.
A batch that passes issues through states is still written step by step on the call, since each step is judged on
the board the steps before it leave.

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
