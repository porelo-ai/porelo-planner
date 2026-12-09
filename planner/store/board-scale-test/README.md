# Board scale test

The [tracker store](../tracker/README.md) measured at the size of a real board: the store, the GitHub adapter's issue
tracker and a fake GitHub of Porelo's forge clients run in one JVM, and each case records what its step asked of GitHub
and how long GitHub would have taken on the longest chain of those requests. It holds tests alone and is never
published.

- It is compiled in every build; its cases run only under the profile `scale`, which sets `skipTests` to false:
  `-Pscale -pl planner/store/board-scale-test -am verify`.
- The cases tagged `target` are the operator's targets the board path does not meet yet; they run only with
  `-Dscale.targets=true`, each printing its figures against its target before it asserts.
- Each step's figures are written to `target/scale/<case>.json`.
- The store opens the adapter's tracker in process through the tracker's factory, anew for each call on the same files,
  as the planner does; it is named in the test sources' package `org.fuin.porelo.build.github.issues`, since the time a
  change takes to settle there is not public. The wire between planner and adapter is covered by the acceptance runs,
  not here.
