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
  `tracker`: `{kind: github, project: <owner>/<number>}` for a GitHub project, or `{kind: local}` for a directory on
  the person's computer. A project without the file, with an empty file or one of comments alone, or without the
  key is refused, saying that `planner.yml` must name a tracker, `github` or `local`.

A `planner.yml` with a key it does not know or a setting of the wrong shape refuses the project, naming the key.

The work rules, `stories/work.yml`, are the one file read elsewhere: always from the planning repository's default
branch, whichever branch the project names. They define the roles of the project's tasks, as
[Task roles in the work rules](task-roles.md) shows.

## The work tools

The same executable checks a range of commits when its first argument is `check-commits`. It starts no server, opens
no port and reads no planner configuration; it answers and exits. Run it from the repository's root:

`release-notes --after <yyyy-mm-dd> --project <name> --repository <clone-url> [--branch <branch>]` prints, as
Markdown, one line per story closed as completed after that UTC day, oldest first: its title, then its id as a link when
the store knows one. It reads the project the way the server does, in a cache folder of its own that it removes after,
so a running planner's clones stay as they are. When `GH_TOKEN` is set, it is the only login used, for `github.com`
alone; otherwise the login Porelo lends through `PORELO_EXECUTABLE` is used. It exits 2 with the reason on stderr when a
store keeps no close times, the login is refused or an option is missing or given twice.

`check-commits <range> [--outside]` checks each commit of a Git range against the shared rules on commit messages.
It reads nothing from a commit's tree. A commit passes when:

- its subject has at most 72 characters, with only trailers below it;
- it holds no issue number, told by its shape or as a GitHub reference;
- it names or credits nobody, in the trailers too, a sign-off's name apart;
- its trailers are only `Assisted-by:`, `Signed-off-by:`, Porelo's own, and one
  `Porelo-Issue: <owner>/<repository>#<number>` per issue, the one place a number may stand;
- no closing keyword such as `Fixes` stands before an issue reference anywhere.

The options:

- **`--outside`**: each commit also carries its author's `Signed-off-by:`.
- **`--event`** instead of a range: the range, and whether it comes from outside, are read from the workflow's event.
- **GitHub's and Dependabot's own commits are exempt**, except with `--outside`, where a commit's recorded names are
  the pull request's own word.

What it answers:

- **Exit 0** is a pass, with one `OK` line on standard output. **Exit 1** is a refusal: each fault on standard error,
  then their count. **Exit 2** is no answer: something could not be read or written, or the arguments are no command,
  in which case the usage is said.
- **`check-commits` reads the Git repository it is run in** and refuses a range that starts with `-`. A log that does
  not split into its commits, because a name, address or message holds Git's separators, is no answer.
- **`issues`, `stories`, `stage` and `check-pushes` are unknown commands.** Each exits with code 2 and says so on
  standard error, before the server starts, with or without a leading `--limits` line.
- **A character from a repository that could steer a terminal** - a control, format or line separator character - is
  written as its `\uXXXX` escape in every line the tools say.
- From the packages it is `/usr/libexec/porelo/planner check-commits HEAD~1..HEAD`.
- **A repository's CI downloads the bare executable** from Artifactory's `porelo-files` repository, pinned by version
  and SHA-256: `porelo-files/porelo-planner/<version>/porelo-planner-<version>-linux-x86_64`. Every push to `main`
  publishes one under its package version, `x.y.z~snapshot.<run>`, and every release under `x.y.z`; the Build's summary
  names the version, the path and the SHA-256. A published executable is never replaced, so a pin holds what it named. A
  change is taken by moving the pin to a newer version and its SHA-256.

## How the window reaches it

- **Only its owner reaches it.** It listens on the loopback address alone, on a port the system chooses, and refuses
  to start on any other address. One planner runs per account and serves every project; a second start refuses
  while the first runs.
- **On Linux it is the system's service, not the window's.** The packages install the systemd user unit
  `/usr/lib/systemd/user/porelo-planner.service`, enabled for no account; once the person opts in, it runs always, the
  window uses it and starts none of its own, and closing the window leaves it running. The unit starts the planner
  with `PORELO_EXECUTABLE=/usr/bin/porelo`, restarts it after a failure, and never after exit code 64 (no limits line)
  or 75 (another planner already runs for the account, which a start beside it says on its standard error). On a stop
  the planner deletes its address file before it ends. On Windows the window starts a planner of its own, which
  stays running after the window and serves the next one through its address file.
- **While the Porelo-Vault is locked** the planner starts and stays up: it serves each board it last read from its
  copy on disk, with `vaultLocked` and a fault saying so, and refuses a call that needs the tracker, a save among them,
  with VaultLocked (503, `Retry-After` and `parameters.retryAfter`). It asks the vault again at each poll, about every
  30 s, and reads the board again by itself once it is open, whether it was opened in the window or with
  `porelo vault unlock`. It has no unlock of its own.
- **The projects it was given are kept** in the file `projects.json` of its state directory, owner-only and replaced
  whole on each change: each project's name, its own repository's clone URL and its branch, never a password. At each
  start the planner opens every kept project and polls it with no window open, trying a project again about every
  30 s while its vault is locked or its remote unreachable. A file it did not write, a link or one over 256 KiB opens
  no project, and the log says why. `DELETE /projects/{project}` forgets a project there and in the running planner.
- **The address file** is `porelo-planner/planner.json` in the account's runtime directory (`XDG_RUNTIME_DIR`),
  written once the planner listens and deleted when it stops:

      {"port":<port>,"token":"<43 base64url characters>","log":"<the log file's absolute path>"}

  `log` names the planner's log file, which may not exist until the planner first writes; the mock mode keeps no log
  and writes no `log`.
  With `XDG_RUNTIME_DIR` unset, the runtime directory is `/run/user/<uid>`, as the window reads it. The file is
  readable by the account alone, in a directory of mode `0700`; the planner refuses to start when the runtime
  directory is missing, is a link, or can be read by another account.
- **No call carries the token; every call is signed under it.** A process that binds the port of a planner that
  ended learns no token, and nothing of the person's: before its first call, after a connection error, a timeout, a
  stream it opens again, a `401`, a change of the address file's port or token, and before each new connection, the
  window asks `POST /proof` with 32 random bytes, and the planner answers an HMAC-SHA256 under the token over its port
  and those bytes. A listener whose answer is not that proof is sent nothing more and is shown as not this account's
  planner, or an older one; the window asks again only after a back-off of up to 30 s, or at once when the address
  file changes.
- **Each request is signed in its `Porelo-Signature` header**: an HMAC-SHA256 under the token over the method, the
  raw target, `Host`, `Content-Type`, the body's SHA-256, a time and a nonce, as `openapi/planner.yaml` gives the form.
  - **Refused with `401`**, `WWW-Authenticate: porelo-planner-request-1`, an empty body and one line in the log: a
    request without one valid signature, with two, with an `Authorization` header, more than 60 s off the planner's
    clock, with a nonce already taken, or with a body larger than 267264 bytes. That is the longest title and body
    GitHub takes with their JSON; the bounds are 1048576 bytes for a new idea, story or issue and 1052672 bytes for
    a stage's result.
  - **No CORS header is ever sent.**
  - **Every other answer carries `Porelo-Answer`**, an HMAC under the token over the request's nonce, the status and
    the body, so the window takes no board or result from a stranger; the changes stream proves its opening this way.
  - **Only `POST /proof` needs no signature**; a proof asked with anything but one challenge gets `400`, empty and
    unlogged.
  - **The token is new on every start**, the mock mode's too.

- **`GET /health` names the planner the window talks to**: its status, the package version (`x.y.z` or
  `x.y.z~snapshot.<run>`, as the packages carry it) and the commit it was built from, `null` for a build without a
  checkout, so a planner left running from an older install is seen at once.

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
starts it, the planner asks `porelo limits --line` of the executable `PORELO_EXECUTABLE` names, which prints the
account's line; a line on the command line comes first, before the mode or work command, and wins:
`porelo-planner --limits services=2.0,machines=1.0,polling=1.0,retries=1.0`.

- **When Porelo cannot give the line** (refused, failing, silent for 10 s or printing no single line) the planner ends
  with exit code 64 and `--limits: <what is wrong>` before anything starts. **Without the option and without
  `PORELO_EXECUTABLE`**, and in the mock mode, every factor is 1.0, so a planner started by hand runs as before.
  `--end-with-input` is no option any more and ends a start with exit code 64. A bad line, the option
  anywhere but first, given twice or written as `--limits=<line>` ends the planner with exit code 64 and
  `--limits: <what is wrong>` before anything starts.
- **`services`**: an answer from GitHub, a Git host or Porelo's own executable; **`machines`**: a git or PowerShell
  call and a save's wait for the project; **`polling`**: how often a followed project is fetched or asked whether it
  changed; **`retries`**: how often a failed read, write or push is made again, and the pause before each try.
- **The duration properties follow their factor too**: `planner.github.read-silence` times `services`,
  `planner.poll-interval` and `planner.github.poll-interval` times `polling`; a value of zero or less of these, or of
  the fixed `planner.keep-alive`, is refused at start, in the mock mode too.
- **Porelo's own executable is handed the same line** before its verb, for its task records and for its credential
  helper.
- **Protocol values stay fixed**: GitHub's rate-limit window, the window in which a change is taken as the
  planner's own, sizes and counts.

## Where it keeps its files

| What | Linux | Windows |
|---|---|---|
| The address file and its lock | `$XDG_RUNTIME_DIR/porelo-planner/planner.json` | `%LOCALAPPDATA%\porelo-planner\planner.json` |
| The work record | `$XDG_STATE_HOME/porelo-planner/<project>/` | `%LOCALAPPDATA%\porelo-planner\state\<project>\` |
| The kept projects | `$XDG_STATE_HOME/porelo-planner/projects.json` | `%LOCALAPPDATA%\porelo-planner\state\projects.json` |
| The clones | `$XDG_CACHE_HOME/porelo-planner/<project>/` | `%LOCALAPPDATA%\porelo-planner\cache\<project>\` |
| The copies of tracked boards | `$XDG_CACHE_HOME/porelo-planner/_boards/` | `%LOCALAPPDATA%\porelo-planner\cache\_boards\` |
| The log, beside the window's | `$XDG_STATE_HOME/porelo/logs/planner.log` | `%LOCALAPPDATA%\porelo\logs\planner.log` |

- Every base is an absolute path read from the environment; a relative path, `..` or, on Windows, a UNC path is
  refused. The property `planner.runtime-directory` overrides the base of the address file, `planner.log.base`
  the base of the log, and `planner.state.base` the base of the kept log level and the kept projects.
- **Only the account reads or writes them.**
  - **On Linux** each directory is the account's own, of mode `0700`.
  - **On Windows** each directory the planner makes gets one access entry, full control for the account, inherited
    by what is made in it and by nothing from above.
  - **A directory of the planner's own, and `%LOCALAPPDATA%`,** is accepted only when its owner is the account,
    `SYSTEM` or the local Administrators, no entry grants another principal a right, and it is no link, junction or
    mount; every directory above it only when no other principal may delete, rename or re-permission it.
  - **Owners and entries are read by security identifier**, never by name; a file system without access lists, such
    as FAT32, makes the planner refuse to start.
- **The window's planning screen reads the address file by the same rules** on both systems before it signs a call
  under the token: on Windows it asks Windows PowerShell of the system's own directory for the owners and entries from the
  drive's root down to `planner.json`, and refuses a `%LOCALAPPDATA%` reached through a link, a substituted drive or a
  mapped share.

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
- **Whether the Build may publish and sign** is read by starting the workflow *Publishing preconditions* by hand: one
  pass or fail line for every secret and variable the publish and signing steps use, for reading, uploading and
  deleting in Artifactory's `porelo-files`, and for the Windows signing key opening as the pinned signer.

See the [decisions](decisions.md) for what holds and why.
