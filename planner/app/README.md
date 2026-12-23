# App

The Spring Boot application that serves the planner over HTTP on two Unix sockets of the account, built into the one native
executable `porelo-planner` with `-Pnative`. It wires the [core](../core/README.md) and the
[stores](../store/README.md) to HTTP and holds no planning rule of its own. With
`release-notes` as its first argument, the executable runs that [work tool](../../doc/how-it-works.md#the-work-tools)
and starts no server;
`exec:exec@planner -Dplanner.args=...` runs it on the JVM after an install. Its answer records, and the
description `GET /openapi` serves, come from the library `porelo-contracts-planner`; the controllers and the bodies they
read stay written by hand.

Run from the source with restarts on every compile, from the repository's root:
`./mvnw -s settings.xml -Pdev -pl planner/app -am compile spring-boot:run`. A second terminal compiles a changed module
with `./mvnw -o -q -s settings.xml -pl <module> compile`, and the planner restarts with it on the same sockets, with a new run that tasks learn
from `GET /run`.

How long the saves of the busiest day wait, how that is replayed and the figures measured:
[Measuring the busiest day's saves](src/measure/README.md).

It traces each call, poll, save and background pass and sends spans, measures and log lines to an OpenTelemetry
collector; [how it works](../../doc/how-it-works.md#the-telemetry) names the environment variables.
