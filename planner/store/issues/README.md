# Issue items

The shape of a story or an issue in a tracker: an item's fields, the sections of its body, its stage comments, and the
mapping of a set of items to the planner's stories and issues. The [tracker store](../tracker/README.md) and the
[local directory store](../local/README.md) both build on it, so a store that keeps the items in a directory needs no
forge client.

It depends on the [store API](../api/README.md) and Jackson alone, and must never depend on a store or on a forge
client.
