# Contributing

Changes to porelo-planner follow the project's guide: how an issue is written, how a change is proposed and
reviewed, and what a commit carries. It is one page for every Porelo repository:
[Contributing to Porelo](https://porelo-ai.github.io/porelo-project/contributing/).

## In this repository

- **Building and testing:** JDK 25, the pinned GraalVM. `./mvnw -B -s settings.xml verify` runs the tests, and
  `-Pnative verify` also builds `planner/app/target/porelo-planner`, checks it asks for exactly the
  baseline of the machine's architecture, x86-64 v1 or ARMv8-A, and starts it once. `-Pnative,dist verify` packs it as
  a `.deb` and an `.rpm` beside it and holds it to the C library floor both declare; the Build publishes them
  from a push to main (snapshots) or a tag `v<version>` (releases).
- **The contract** with the window is the planner's OpenAPI description, so a change to what it answers is made
  together with the window.
- **Requirements** are in the repository's [GitHub Issues](https://github.com/porelo-ai/porelo-planner/issues).
