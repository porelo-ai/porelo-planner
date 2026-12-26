# Board scale test

The [tracker store](../tracker/README.md) and planner's board chain checked at growing board sizes. The module holds
tests alone and is never published.

- Ordinary `verify` runs `BoardChainGrowthTest` over 1000, 2000, and 4000 issues, with one story per ten issues.
  Separate workloads measure a whole read through the wire, mapping decoded answers, one `/stories` page, one
  `/outline` page, a `ChangedSince` look laying on one edited issue, and a fresh planner opening through its first pages.
- The fake tracker serves generated replies over a local Unix socket through the real wire and issue codecs.
  The page workloads call the actual controllers and services. No credential, external service, or board copy is used.
- The growth kit records medians, CPU and allocation samples, and GC pauses under `target/growth`.
  Fixture creation is outside the measurement; encoding and decoding on the in-process wire count in the wire workloads.
- Every workload checks its allocated bytes, with a factor of 2.5 per doubling. Its times are only printed, since they
  jump from size to size by chance.
- One test counts how often each workload calls a method of an item, at 1000 and at 4000 issues, and allows 5 times
  as many calls. JFR counts them exactly, so the count is the same on every machine. A scan over values already taken
  out of the items, such as a list of their ids, is not counted.
- Each workload also has a budget of allocated bytes per issue, half again what it allocated at its largest on the
  build machine. The `/stories` page, the `/outline` page, and the change look allocate little, so a measured run
  repeats them (40, 40, and 20 times); their budgets are per issue of one repetition, and a run is held to that budget
  times its repetitions.
- One more test measures planner starts, not board growth: a planner start through an installed adapter, started as
  the planner starts it, until its first `/stories` page, which must come from a board with at least one issue and
  no fault. `-Dplanner.chain.adapter=<launcher>` names the adapter's executable launcher and
  `-Dplanner.chain.cache=<directory>` the cache directory it gets as `XDG_CACHE_HOME`; `-Dplanner.chain.board`
  names another board than the planner's own. The adapter gets a harmless access text, no token, so it answers from
  that cache. A run at a size of n is n starts; the test checks a budget of wall time and allocated bytes per start,
  the wall time set from a native adapter's start on the build machine. Without `planner.chain.adapter` it is
  skipped and says so. The board's growth through an installed adapter is measured by a separate end-to-end fixture.
- The profile `scale` additionally compiles and runs the GitHub cases under `src/scale/java`, using the GitHub
  adapter's unpublished test artifacts installed by the operator. They record request counts and simulated GitHub
  latency under `target/scale/<case>.json`. Cases tagged `target` also require `-Dscale.targets=true`.
