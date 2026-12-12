# Store

This grouping module holds the planning store's [interface](api/README.md), its implementations in
[a tracker](tracker/README.md) and [local directories](local/README.md), the reading of the
[project's own repository](git/README.md) that opens them. A tracked board starts with a whole read from the
adapter's cache; the planner holds its board in memory. Nothing outside the project repository's module knows Git.

The stores share [private file checks and project locks](files/README.md) and the [shape of an issue item](issues/README.md), which carries no forge client.

The tracker's [board scale test](board-scale-test/README.md) checks the board chain's growth in every build. The
profile `scale` also measures the GitHub adapter against a fake GitHub at a real board's size.
