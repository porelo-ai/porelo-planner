# App

The Spring Boot application that serves the planner over HTTP on the loopback address, built into the one native
executable `porelo-planner` with `-Pnative`. It wires the [core](../core/README.md) and the
[stores](../store/README.md) to HTTP and holds no planning rule of its own. With `check-commits` or
`release-notes` as its first argument, the executable runs that [work tool](../../doc/how-it-works.md#the-work-tools)
and starts no server;
`exec:exec@planner -Dplanner.args=...` runs it on the JVM after an install. Its answer records are generated from
`openapi/planner.yaml` into `target/generated-sources` when it is built; the controllers and the bodies they read stay
written by hand. On Windows, `-Pnative,windows` builds `porelo-planner.exe` and packs it with its licenses and notices
into a ZIP in `target/windows`.

Run from the source with restarts on every compile, from the repository's root:
`./mvnw -s settings.xml -Pdev -pl planner/app -am compile spring-boot:run`. A second terminal compiles a changed module
with `./mvnw -o -q -s settings.xml -pl <module> compile`, and the planner restarts with it on new port and token; the
window reads them when it reaches the planner again.
