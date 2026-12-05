# Store

This grouping module holds the planning store's [interface](api/README.md), its implementations in
[GitHub Issues](github/README.md) and [local directories](local/README.md), the reading of the
[project's own repository](git/README.md) that opens them, and the [local copy](cache/README.md) of a tracked
project's board. Nothing outside the project repository's module knows Git.

The stores share [private file checks and project locks](files/README.md) and the [shape of an issue item](issues/README.md), which carries no forge client.
