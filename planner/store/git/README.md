# Project repository

This module clones the project's own repository with the person's Git login and reads `project.yml`,
`planner.yml`, its workflow and work rules. It opens the selected [tracker](../tracker/README.md) or
[local directory](../local/README.md) store through the [store API](../api/README.md); a project without
an explicit tracker is refused.
