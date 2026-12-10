# Private files

This module checks private directories and files and holds file-backed project locks for the
[Git](../git/README.md) and local directory stores. It depends on neither Git nor a tracker client;
POSIX owners and modes enforce the account boundary.

It keeps a project's plan and its events as revisions and bytes ([how](../../../doc/how-it-works.md#the-plans-files)),
knowing no plan; it depends on the [store interface](../api/README.md) alone of the planner's modules.

It also formats durations in seconds for store and application diagnostics, keeping their fractions.
