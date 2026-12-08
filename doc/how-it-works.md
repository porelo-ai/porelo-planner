# How the planner works

What the planner does inside, how the window reaches it, where it keeps its files and how it is built. What it is
for, and how to install it, are on the [overview](index.md).

## What it does

- **It reads the planning store** the project's `planner.yml` names: the stories and the issues, with their
  sub-issues, of each repository, in the states of the project's workflow, from GitHub's tracker or from a directory
  on the person's computer.
- **It writes state changes straight to the store**, with the person's own login on GitHub or into the local
  directory.
- **A blocker frees the issues it blocks when its building ends**: the move out of the building rule's working state
  into that rule's next state, by a run or by hand, removes the blocked-by link from every issue of the board it
  blocks, in the same save, so their work can start at once. A blocker sent back to building gets no link back.
- **It answers the open issues that are no items of a GitHub-tracked project**, as one made by hand on GitHub is, in
  the board's `unlisted`, which the window shows apart from the board; the local directory store and the mock mode
  answer it empty.
- **It tells the window of changes** over Server-Sent Events, whether the planner made them or someone else did.

## The planning repository's settings

The planner clones the project's own repository with the person's own Git login and reads its own settings there,
at the commit it reads `project.yml` at, and never from Porelo's `project.yml`; a `tracker` key left there is ignored, and Porelo
refuses it once it no longer reads it:

- **`planner.yml`**, beside `project.yml`, names the tracker that keeps the stories and issues under its one key
  `tracker`: `{kind: adapter, adapter: <name>, project: <owner>/<number>, board: <https address>}` for a board an installed
  adapter's issues service serves (the adapter found as Porelo finds it, `adapters/<name>/adapter`, the person's
  token for the instance lent to each call), or `{kind: local}` for a directory on the person's computer. A project
  without the file, with an empty file or one of comments alone, or without the key is refused, saying that
  `planner.yml` must name a tracker, `adapter` or `local`. A `kind: github` is refused, naming the adapter form; GitHub
  is reached through the GitHub adapter, `adapter: github`.

A `planner.yml` with a key it does not know or a setting of the wrong shape refuses the project, naming the key.

The work rules, `stories/work.yml`, are the one file read elsewhere: always from the planning repository's default
branch, whichever branch the project names. They define the roles of the project's tasks, as
[Task roles in the work rules](task-roles.md) shows.

## The work tools

The same executable runs a work tool when its first argument names one. It starts no server, opens no socket and
reads no planner configuration; it answers and exits.

`release-notes --after <yyyy-mm-dd> --project <name> --repository <clone-url> [--branch <branch>]` prints, as
Markdown, one line per story closed as completed after that UTC day, oldest first: its title, then its id as a link when
the store knows one. It reads the project the way the server does, in a cache folder of its own that it removes after,
so a running planner's clones stay as they are. A `--limits` line before it sets the factors of its waits and tries and
of the login Porelo lends, as it does the server's. When `GH_TOKEN` is set, it is the only login used, for `github.com`
alone; otherwise the login Porelo lends through `PORELO_EXECUTABLE` is used. It exits 2 with the reason on stderr when a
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
  publishes one under its package version, `x.y.z~snapshot.<run>`, and every release under `x.y.z`; the Build's summary
  names the version, the path and the SHA-256. A published executable is never replaced, so a pin holds what it named. A
  change is taken by moving the pin to a newer version and its SHA-256.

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
  after a failure, and never after exit code 64 (a refused command line) or 75 (another planner already runs for the account, which a start beside it says on its standard error). The planner ends itself with exit code 3 once its executable was replaced (a new file, by its size, time and inode) or the
  limits line porelod gave and it keeps changed while it runs on that line, so the unit starts it anew. It waits for
  every step that writes: a pass that starts tasks, a pass that takes a task's events, and a read of reports or of
  places; a request in flight finishes in the shutdown the end asks for, as at a stop. A planner started by hand ends
  the same way and nothing starts it again. The unit file is read again by the user manager only at its reload
  (`systemctl --user daemon-reload`) or the next sign-in, which no package script asks for, so a changed unit file
  takes effect then. On a stop the planner deletes its sockets before it ends.
- **It asks porelod over its socket**, `porelo/porelod.sock` in the runtime directory: task records, reports, what is
  open at a review, the limits line and the judging of a task's signature. porelod's stream of tasks tells it at once
  of a change; only a review's decision, which no stream tells, is asked for every minute. While porelod does not
  answer, the planner serves the board, reads nothing as none, lets no task's call through, says so in `/health`
  (`poreloAnswers`) and connects again by itself, after at most 60 s times `polling`.
- **While the Porelo-Vault is locked** the planner starts and stays up: it serves each board it last read from its
  copy on disk, with `vaultLocked` and a fault saying so, and refuses a call that needs the tracker, a save among them,
  with VaultLocked (503, `Retry-After` and `parameters.retryAfter`). It asks the vault again at each poll, about every
  30 s, and reads the board again by itself once it is open, whether it was opened in the window or with
  `porelo vault unlock`. It has no unlock of its own.
- **It plans the projects Porelo lists on its computer, with no window.** It follows porelod's list of projects
  (`WatchProjects`) and opens and polls each project of it that it plans, trying one again about every 30 s while its
  vault is locked or its remote unreachable. A project a host other than this computer carries is left out, and
  `GET /projects` answers it as `elsewhere` with that host's name; one whose host Porelo has not said yet is answered
  `unknown` and not planned until it has, and an absent host after an earlier answer keeps that answer. A list that
  cannot be read closes nothing and is asked for again. `GET /projects` answers every project of the list with its
  state and, once open, its needs-you count, with an `ETag`. A `projects.json` an earlier planner left in the state
  directory is deleted once at the start.
- **The sockets** are `porelo-planner/planner.sock` and `porelo-planner/tasks.sock` in the account's runtime
  directory (`XDG_RUNTIME_DIR`, else `/run/user/<uid>`), bound once the planner holds the folder's lock
  `planner.lock` and deleted when it stops; a socket a dead planner left is removed under the lock before the new
  one binds. Each socket has mode `0600` in a folder of mode `0700`; the planner refuses to start when the runtime
  directory is missing, is a link, or can be read by another account, and when a socket's path is longer than the
  106 bytes the JDK binds. The client jar's `PlannerSockets` finds them by the same rules and checks owner, type and
  mode of each before a call.
- **The socket decides the caller.** Every call over `planner.sock` is the person's, with no token and no signature.
  Over `tasks.sock`, `GET /run` answers the 32 random bytes of this start, and every other call must carry one
  `Porelo-Task-Signature`, as `openapi/planner.yaml` gives the form: a task's SSH signature over the method, the raw
  target, `Host: localhost`, `Content-Type`, the body's SHA-256, a time and a nonce, closed by the SHA-256 of the run's
  bytes, so a signature made for an earlier start fails.
  - **Refused with `401`**, an empty body and one line in the log: a call over `tasks.sock` without one valid task's
    signature, with an `Authorization` header or another `Host`, more than 60 s off the planner's clock, with a nonce
    already taken, and a call over either socket with a body larger than 267264 bytes. That is the longest title and
    body GitHub takes with their JSON; the bound is 1048576 bytes for a new idea, story or issue. `GET /run` over `planner.sock` answers `404`.
  - **The run is new on every start**, the mock mode's too.

- **`GET /health` names the planner the window talks to**: its status, the package version (`x.y.z` or
  `x.y.z~snapshot.<run>`, as the packages carry it), the commit it was built from, `null` for a build without a
  checkout, so a planner left running from an older install is seen at once, and its log file's path, absent in the
  mock mode, which keeps no log.
- **`GET /projects/{project}/work` reads a project's running work in one answer**: each run with a task at work or
  an issue asking the person, with its tasks, every open item asking the person with the board's reason, and the keys
  the runs still want by purpose. A task that ended stays named while such an item names its issue; a task no run of
  this planner started is never named. It answers from the planner's own record and starts no read of a store.

## The mock mode

`porelo-planner --mock` serves the window's mock board, for the window's planning tests, through the same API and
Server-Sent Events, with no Git and no network. Each project gets its own board in memory; a move saves into it with a
new revision and a change event, one fixed story answers `PartlySaved`, and `POST /mock/reset` restores every board and
forgets the projects given. Only the option turns the mode on, and it refuses to start unless its runtime directory
is set - `XDG_RUNTIME_DIR`, or the property `planner.runtime-directory` - and is not the account's own, so the
person's window never finds a mock.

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
  `planner.poll-interval` and `planner.github.poll-interval` times `polling`; a value of zero or less of these, or of
  the fixed `planner.keep-alive`, is refused at start, in the mock mode too.
- **Porelo's own executable is handed the same line** before its verb, for its credential helper.
- **Protocol values stay fixed**: GitHub's rate-limit window, the window in which a change is taken as the
  planner's own, sizes and counts.

## Where it keeps its files

| What | Where |
|---|---|
| The sockets and their lock | `$XDG_RUNTIME_DIR/porelo-planner/planner.sock`, `tasks.sock`, `planner.lock` |
| The work record | `$XDG_STATE_HOME/porelo-planner/<project>/` |
| The limits line porelod last gave | `$XDG_STATE_HOME/porelo-planner/limits` |
| The clones | `$XDG_CACHE_HOME/porelo-planner/<project>/` |
| The copies of tracked boards | `$XDG_CACHE_HOME/porelo-planner/_boards/` |
| The log, beside the window's | `$XDG_STATE_HOME/porelo/logs/planner.log` |

- Every base is an absolute path read from the environment; a relative path or `..` is refused. The property `planner.runtime-directory` overrides the base of the sockets, `planner.log.base`
  the base of the log, and `planner.state.base` the base of the kept log level and the work record.
- **Only the account reads or writes them.**
  - Each directory is the account's own, of mode `0700`, reached through no link.
- **The window's planning screen reaches `planner.sock` only through the window's connection**, which says when the
  planner is out of reach, absent, refused or not proven to be the account's own.

### The log

- **One line per entry** - time, level, class and words, never a stack trace: the start, each board read with the
  faults it left out, each save, the tasks offered and each task's report, refused calls by their kind, and at DEBUG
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
  group or others; `logs/` is the account's alone, and a start refuses one that is not, naming it.
- **The file is opened only once the planner holds its one-planner lock.**

## How it is built

- **One native executable**, built with GraalVM for any x86-64 CPU. Its parts are libraries compiled into it:
  - `core`, the planning rules in plain Java;
  - `store/api`, the store's interface;
  - `store/git`, the store in Git;
  - `app`, the Spring Boot application serving the REST API.
- **The OpenAPI description is the contract with the window.**
- **Whether the Build may publish** is read by starting the workflow *Publishing preconditions* by hand: one
  pass or fail line for every secret and variable the publish steps use, for reading, uploading and
  deleting in Artifactory's `porelo-files`.

See the [decisions](decisions.md) for what holds and why.
