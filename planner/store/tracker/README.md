# Tracker store

The planning store in a tracker: a project's stories and issues as issues and sub-issues, their states and sums as
fields of one board, read and written with the person's own access. It reaches every tracker through an installed
adapter's issues service (`kind: adapter`, GitHub through the GitHub adapter), the person's token lent to each call and
never kept by the adapter. It implements the
[store API](../api/README.md) and knows no Git; the project's own files reach it through the
[project repository](../git/README.md).

Where each part of a story and an issue stands in GitHub is in
[Stories and issues in GitHub Issues](../../../doc/github-issues.md).

An adapter board is kept on disk as a [copy](../cache/README.md): a start serves it at once and the first poll reads
the tracker; a failed save or a refused access removes it.
