# Porelo Planner

Porelo Planner is the bridge between your project's issue tracker and the agents that do the work in Porelo's
tasks.

- **No tracker of its own.** It replaces neither Jira nor GitHub Issues: the stories, the larger pieces of work, and
  the issues each story is made of stay in the tracker, such as GitHub Issues and a GitHub project, where people keep
  writing and reading them as before.
- **It plans the work.** It reads the tracker's stories and issues and plans which tasks run, in which order and by
  which agent.
- **It writes back what happened**, so the tracker always shows where the work stands.
- **Agents can work the board too.** While the window runs, an AI agent reads and changes stories and issues
  through `porelo-mcp planner`; see [Planner MCP](https://porelo-ai.github.io/mcp/planner-mcp/).

![The planner between the issue tracker and Porelo's tasks](images/planner-bridge.svg)

For example, a person opens the board in the Porelo window, sees a story waiting in Backlog and asks for its work.
The planner reads the story's issues from GitHub and proposes, by the project's work rules, which issue is built
first and by which agent and model; the window starts those tasks in Porelo. As each task ends, the planner moves its
issue on in GitHub, for example to Review, with the person's own login, so the tracker always shows where the work
stands.

The window shows the plan in two views:

- **[The board](board.md)**: the stories in columns by stage, from the first idea to done.
- **[Open work](open-work.md)**: the stories by what is left to build, the most first.

## How it is installed

- **From the same package repositories as Porelo**, as `porelo-planner`, a `.deb` and an `.rpm` for x86-64. The
  executable is `/usr/libexec/porelo/planner`, run as the systemd user service `porelo-planner`, which the
  packages install for no account. It needs glibc 2.34 or newer and zlib.
- **A person opts in once**, through the window or with `systemctl --user enable --now porelo-planner` and
  `loginctl enable-linger`: the planner then runs always, at boot without a sign-in and after a sign-out.
  `systemctl --user status porelo-planner` and `journalctl --user -u porelo-planner` show it;
  `systemctl --user stop porelo-planner` or `disable` ends it, and `loginctl disable-linger` ends it at the next
  sign-out. On Windows the window starts a planner of its own.
- **On Windows, from the same Artifactory** under `porelo-dist-windows/porelo-planner/`, as an MSIX or a ZIP for
  x86-64. The MSIX puts `porelo-planner.exe` on the PATH through an app execution alias; the ZIP is unpacked into a
  folder the person puts on the PATH. It needs Git for Windows and nothing else. Beside them lie `SHA256SUMS`, the
  public certificate the MSIX is signed with, and a Sigstore bundle, against which
  `gh attestation verify <file> --bundle <name>.sigstore.json --repo porelo-ai/porelo-planner` shows that this
  repository's Windows workflow made the file.
- **The licenses of what it compiles in** stand in full in `THIRD-PARTY-NOTICES`, under
  `/usr/share/doc/porelo-planner/` from the `.deb`, as a `%license` file from the `.rpm` and beside the executable on
  Windows: every library's own
  license and notice texts, those of what it embeds, the standard text of each license its POM names, and the Java
  runtime's.

## How it works, in short

The planner is one program on the person's own computer, which the window starts and stops. It reads the plan from
the project's tracker or from a directory on the person's computer, writes each change straight back, and tells the
window of every change, its own and other people's. Only the person's own account can reach it. Porelo itself knows no
stories or issues; it only runs the tasks the window starts.

- [How the planner works](how-it-works.md): what it reads and writes, its settings, how the window reaches it, time
  limits, where it keeps its files and how it is built.
- [Stories and issues in GitHub Issues](github-issues.md), [Task roles in the work rules](task-roles.md) and the
  [decisions](decisions.md).
