# Porelo Planner

<img src="doc/images/crazy-chicken.svg" width="350" alt="Crazy chicken - just hatched">

> **Crazy chicken - just hatched.** Interfaces, formats and even the purpose may change any day. Use it only to try
> ideas, never to build on.

Porelo Planner is the bridge between a project's issue tracker, such as GitHub Issues, and the agents that do the
work in Porelo's tasks.

- **No tracker of its own**: the stories and issues stay where people keep them.
- **It plans the work**: which issue is built first, and by which agent and model.
- **It writes back what happened**, with the person's own login.

![The planner between the issue tracker and Porelo's tasks](doc/images/planner-bridge.svg)

For example, a person opens the board in the Porelo window, asks for a story's work, and the planner proposes which
issue is built first and by which agent and model; it starts those tasks through Porelo, and as each ends it moves the
task's issue on in the tracker with the person's own login.

<a href="doc/images/planner-board.png"><img src="doc/images/planner-board.png" width="320" alt="The board: the project's stories in columns by stage, each card with its priority, open issues and time left"></a>

## How it is installed

From the same package repositories as Porelo, as `porelo-planner`: a `.deb` and an `.rpm` for x86-64 and for
arm64, for Linux, the Linux of WSL included; a person on Windows uses the planner of the WSL distribution. It runs as
the account's service. The [documentation](doc/index.md#how-it-is-installed) names what each package needs and how to
check where it came from.

## In short, technically

The planner serves a project's stories and issues to the Porelo window over a REST API described in OpenAPI, with
Server-Sent Events for changes. It runs as a GraalVM native executable on the computer the window runs on, reads the
project's settings from its Git repository, and reads and writes the stories and issues in the tracker, a board an installed
adapter serves, such as GitHub's Issues and Projects through the GitHub adapter, or a local directory, with the person's own login. Its [parts](planner/README.md)
are compiled into that one executable; the window's planning [screen](screen/README.md), a Flutter package the window
embeds, is built beside it, with a [test app](screen-app/README.md) that shows the screen alone and is only run from
the source. The CI's [clean-up](tool/cleanup/README.md) of old snapshot executables is built on its own, outside the reactor, and never shipped.
See the [documentation](doc/index.md), [contributing guide](CONTRIBUTING.md), and [security policy](SECURITY.md).
