# Project repository

This module clones the project's own repository with the person's Git login and reads `project.yml`, `planner.yml` and
its workflow. It also answers the text of one file of the default branch, or why that file could not be read, which is
how the app gets the work rules; a failure there refuses no project. It opens the selected
[tracker](../tracker/README.md) or [local directory](../local/README.md) store through the [store
API](../api/README.md); a project without an explicit tracker is refused.
