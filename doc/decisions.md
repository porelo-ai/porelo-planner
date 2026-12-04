# Decisions

What holds and why: one row per decision, and its full text below.

| Covers | What holds |
|---|---|
| Store | [A store takes a change at once](#a-store-takes-a-change-at-once) |
| Build | [One native executable of four parts](#one-native-executable-of-four-parts) |
| License | [Everything the executable links is under the LGPL or more permissive](#everything-the-executable-links-is-under-the-lgpl-or-more-permissive) |
| Work | [A story's work is recorded on the computer it runs on](#a-storys-work-is-recorded-on-the-computer-it-runs-on) |
| Access | [The planner asks porelod over its socket](#the-planner-asks-porelod-over-its-socket) |
| Work | [The window tells the planner of its tasks](#the-window-tells-the-planner-of-its-tasks) |
| Access | [One planner per person](#one-planner-per-person) |
| Store | [The planner keeps its own clone](#the-planner-keeps-its-own-clone) |
| Store | [The store owns the checks and records of its stories and issues](#the-store-owns-the-checks-and-records-of-its-stories-and-issues) |
| Access | [The window never sends the planner's token](#the-window-never-sends-the-planners-token) |
| Access | [A lent login is Porelo's alone](#a-lent-login-is-porelos-alone) |
| Access | [A save takes a token held for one poll interval](#a-save-takes-a-token-held-for-one-poll-interval) |
| Access | [The planner ends with the window that started it](#the-planner-ends-with-the-window-that-started-it) |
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

## The window tells the planner of its tasks

The planner talks to no Porelo. The window, which starts a story's tasks with Porelo's `Start` and watches them
already, tells the planner of every change of such a task - started, ended, stopped - and the planner judges what
follows from it. A change told twice is taken once.

## One planner per person

A planner serves one person, on their own computer or under their own account on a host, with their own Git login,
clones and token; several people on one host each start their own. A planner shared by every user of a host would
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
answers, so every store has it alike. Every repository's issues are checked against the project's one workflow, and
which issue prefixes a repository owns stays in `project.yml`, since the prefixes mark the project and not only its
issues.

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

## The window never sends the planner's token

A planner that ended leaves its port free, and another account's process may bind it on the loopback address. So the
token never travels: each request is signed under it, each answer proves itself under it, and before the window sends
anything on a new connection the listener proves it holds the token. A listener that cannot is sent nothing more.

Accepted risks:

- **A slow body holds a thread.** The planner reads a body of up to 1052672 bytes before it checks the signature, so
  another local account can hold a thread per slow connection until the connection times out. The exposure is the
  planner's availability on the loopback address alone, never the token or the person's data; a planner reachable
  from more than the loopback address would change the answer.
- **One connection's opening.** The proof and the request travel on different connections, so a listener swapped in
  between them gets one request: its signature but never the token, with the project's name and the body. Its
  answer is refused for want of a proof. It stays because the window is kept to one connection's opening; a proof
  bound to the request's own connection would change the answer.
- **The changes stream's events are unproven.** Only the stream's opening is proven; an event cannot be forged
  without first taking the connection, and every reopen proves the planner again.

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

What the planner reads of Porelo - task records, reports, reviews, the limits line, the judging of a task's signature -
comes over porelod's Varlink socket, one connection per call, and a stream tells of a task's change. One interface
takes the place of a process per read and of parsing a command's output, and an answer that does not come is an error,
never an empty list. The socket is used only in a directory of the account alone, when it is no link and when its
listener runs as the account. The lent login stays with Porelo's executable, since no value of the vault crosses the
socket.

## The planner ends with the window that started it

A planner the window started ends when the window's end of its input pipe closes, a hard kill included, so a planner
of an older install never keeps serving a newer window. A planner started by hand reads nothing on its input and runs
until it is stopped.

## A reported idea is saved once per task and report number, not per read

The planner takes a discussion's idea from the reports its task makes, and saves one story per task name and report
number, so a read made again or after a restart makes nothing twice.

## A story is the sum of its issues

A story is only a convenient way not to move its issues one by one, and it stands for their sum. Its state, what a
Start or a move of it allows, and what holds for it are always computed from its issues; the planner keeps no state
of its own for an open story. An open story moves only through a Start, which moves its issues, or by hand to close
it or to reopen it once closed. A story is set Finished only once every issue of it stands in Review, Finished or Rejected, and that move
takes no issue along, so a story is never closed over open work; only a person sets it. An issue move in a story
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
be moved back. A story moved to Finished takes its issues that stand where the work rules' last work leads, and only
those, judged on the states the whole batch leaves, to Finished with it, each settled as its own move would be; the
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

## A tracked board starts from its own copy, written by Apache Fory

A board tracked on GitHub is kept as a copy on the person's computer, so a start shows it at once and a look for
changes reads again only what changed, not the whole project. The copy lies in the planner's cache, a file the person
alone may read and write, checked on every read, and is never the truth: one the planner cannot read, or one written
for another project, commit or set of repositories, is dropped and the board read whole. Apache Fory writes it, with
its strings compressed, the copy's records registered with it and its serializers made when the executable is built.
On a board of 1,388 items, measured in the native executable against the same copy written as strict JSON by Jackson,
a write took 25 ms against 59 ms (16 ms with the strings compressed), a read at start 18 to 22 ms against 57 to
74 ms (14 to 16 ms compressed), and the file 4.6 MB compressed against 5.4 MB. The price is 13 MB more executable, a
copy no person can read, and a build that warns of Fory's use of `sun.misc.Unsafe`, which a later JDK may refuse;
the copy is then dropped and the board read whole, as with any copy the planner cannot read. Fory carries the Janino
compiler it builds its serializers with inside itself, so its separate jars are not linked.

## A save's links go in one request, and a refused one stops none of the others

Blockers and sub-issues are written by GraphQL mutations of at most eight aliased parts, as many as GitHub applies well
within the ten seconds after which it ends a request with a 502. GitHub runs the parts in order and goes on after one it
refuses, so the links after it stand: the save is then partly saved, names the link refused and sends no further
request, and the same save again sends only what is missing. A link GitHub refuses is judged by a read, not by GitHub's
words: one that stands as it was to be is done. After a lost answer, or one that cannot be read, each part is read back;
a sub-issue is judged by its own parent, since a story's list may be longer than one read. Each link made takes a turn
of the pace, as GitHub counts what creates content. A place among a story's sub-issues has no such mutation and stays a
call of its own, after the links; so does the link of a new issue.

## A board change reads its items once, so a field edited within ten seconds may be written over

A board change reads the items it writes in one request before the first write and once after the last, where each item
had reads of its own before: four issues cost one read before and one after. GitHub offers no conditional write, so a
field, a worker or a link that a person edits between that read and the issue's write is written over without a word.
The bound on that time is one constant, `CallReads.KEPT`, ten seconds: an issue begun later is read again, and an edit
made meanwhile is refused as changed. An issue written alone is read one request before its write. A title or a text
keeps its own read right before its write, since a person's words cannot be set again as a field can. An issue the call
wrote itself keeps the view read before, so its own write refuses nothing; past the bound it is read again too, and one
in which anything differs but what the call wrote is refused as changed when the change touches a part the save writes;
a save of another part goes on, merged onto the issue as it stands, and leaves the person's change as it is. The bound
is counted to the begin of each save: between a save's own read and its write lies the race no conditional write
closes. The read after the call shows what stands.
Each story the issues join is written once, after the issues. A story an issue's fields raise is written in that
issue's own save, so a planner that stops between the two resumes the raise, and an issue that was refused raises
nothing; an issue that needs no more than an earlier one raised writes none, and one that needs more writes it again. A
new issue is made with its texts, fields, worker, story and the raise of that story in one save, then all their
blockers are written in one save. A stop between a new issue and its raise holds the raise for the person, since the
new issue's link moved the story; a stop before the blockers leaves the issues without them, and the same call sent
again makes again an issue made whole under no story, since a person may want two alike. A new issue refused before
anything was written is not kept to be sent again, since its caller sends it again. The answer names each issue made,
refused later or not. A link to a story is a call
of its own for each new issue, as GitHub takes one at a time, and it is what tells an earlier try's issue from a
person's.
A state is moved by a save of its own, with its own reads, after all other parts of the call, from the state the call
read the issue in: an issue that stands in another state by then, neither the target nor a state passed, is refused as
changed, so a state a person set during the call is not moved over. So the parts of an issue
listed after one whose move fails because GitHub cannot be reached or is busy stand already, and only its state is
refused, as PartlySaved; an issue with no state of its own is SAVED. A story whose write is refused
before anything is written, for an issue named in the refusal, is tried again without that issue; a refusal that names
none keeps out every issue that would join, and what may pass, such as a locked vault, is not tried again. The call's
time is asked before each issue that has nothing written yet: before its parts, its story, each further try of that
story, and its state. A group the planner's own judgment refuses as a whole writes none of its parts. A read after
the call that fails answers the issues as SAVED without a version.
