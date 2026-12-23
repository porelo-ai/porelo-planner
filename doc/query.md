# Asking the planner a question

An agent asks the planner a question in a small query language and gets typed rows back, so a question needs no reading
of the whole board. Two operations answer it, each over its own views:

| Operation | Over HTTP | Reads |
|---|---|---|
| `queryTracker` | `POST /projects/{project}/query` | the board alone |
| `queryPlans` | `POST /projects/{project}/query/plans` | the plans, the runs and Porelo's records of their tasks, with the board read together with them |

An agent reaches each as the tool of that name of `porelo-mcp planner`; the JSON body holds `text` and, to follow an
answer's pages, `after`. The language, its bounds, the pages and the refusals are the same for both.

## The language

```
SELECT id, state FROM issues WHERE priority = 'High' AND size IN ('XS', 'S', 'M') ORDER BY id
SHOW VIEWS
SHOW COLUMNS FROM issues
```

- **One view, named columns.** `SELECT` takes the columns by name, each once, and no `*`. `ORDER BY` takes any column
  but a list, `ASC` or `DESC`; a missing value counts as the largest, so it ends an ascending order.
- **Conditions** use `=`, `<>`, `!=`, `<`, `<=`, `>`, `>=`, `[NOT] IN (...)`, `[NOT] BETWEEN a AND b`,
  `IS [NOT] NULL` and `[NOT] LIKE 'x%'` or `'%x'`, joined by `AND`, `OR`, `NOT` and parentheses. A pattern has one
  `%`, at its start or its end; `_` is a plain character; the match is case-sensitive.
- **A missing value is not equal to anything.** A comparison with it is unknown and keeps the row out, also under
  `NOT`; `IS NULL` is the test for it. `= NULL` is refused.
- **Types.** A number compares with a number, whole or decimal. A time is compared with an ISO-8601 text such as
  `'2026-11-29T10:00:00Z'`. A truth value takes only `=`, `<>`, `!=`, `[NOT] IN` and `IS [NOT] NULL`. A list column takes
  only `IS [NOT] NULL`.
- **Bounds.** At most 4000 characters, 200 predicates, 200 values in one `IN`, 32 levels of parentheses and `NOT`.
- **Not in the language:** joins, subqueries, functions, grouping, limits, writes. A word of them is refused by name.

## The views

`queryTracker` answers these:

| View | One row per |
|---|---|
| `issues` | issue, with its story, since when it stands in its state, minutes left, first open blocker and whether it stands behind its story |
| `stories` | story, with its issues and minutes left |
| `blockers` | wait of an issue, on the board or outside it |
| `breaches` | breach of a story rule, with the issues that stand behind their story |

`queryPlans` answers these:

| View | One row per |
|---|---|
| `runs` | run of work the caller sees |
| `runIssues` | issue a visible run follows, with its reading rounds and kept place |
| `durations` | repository and size, and the project per size: samples, median and 80th percentile of the minutes finished issues took, and their source |
| `offers` | offer of a visible run, ended ones too, with its role, agent and status |
| `plan` | the project's newest running plan, else its newest ended one: its id, state, revision, end and token bound, as `getPlan` answers it |
| `placements` | placement of an issue of the plan, `<story>:<issue>` as `groupId`, with its agent's lane, sub-lane, repository, kind, position and reason, in order |
| `planEvents` | event the plan's log keeps, with its maker and reason; a task's offer only on a run you own |

A view of one operation is an `UnknownView` to the other, and the refusal names the views there are. `SHOW VIEWS` lists
the operation's own. Whether a task works an issue is asked of `queryPlans`: `offers` says it per offer.

`stateSince` is the time the issue entered its state, as its store knows it: the GitHub store reads it from the project's Status value, and a store that cannot tell, such as the Git and local stores, answers null, so `WHERE stateSince < '2026-11-01T00:00:00Z'` never matches such an issue.

`SHOW COLUMNS FROM view` lists the columns with their types and whether they may be null. A first open blocker is the
first of the issue's blockers that is not done; a blocker in review counts as done, as does one in a later
state that counts as built.

`offers` lists the runs by their start and then each run's offers in the order the run holds them.

`durations` answers a size's median and 80th percentile from at least five finished issues: a repository with fewer of
a size takes the project's figures, `source` `project`, and a size with fewer than five in the whole project has none,
`source` `none` with both null. Each repository's row and the project's own row of the size, with a null `repository`,
name the counts behind them in `samples` and `projectSamples`; a repository has a row for every size the project
measured, with `samples` 0 where it has none of its own. `WHERE repository IS NOT NULL` gives the repositories' rows
alone, and `WHERE source <> 'none'` only rows with figures.

`durations` reads Porelo's records of the project's tasks, which takes a subprocess, so it is slower than the other
views. Without a Porelo executable it answers no rows; when Porelo does not answer it is refused as `ViewUnavailable`.

## What a caller sees of running work

A member of the project sees every run, with the columns that say where it stands. The columns that hold a person's
words, held items and kept places, and in `offers` the six columns `offer`, `atWork`, `fromPlace`, `task`,
`container` and `machine`, are filled only for the runs the caller owns and are null for the others, before the text
runs, so no condition or order can reveal them. `task`, `container` and `machine` are also null for everyone until
the offer's task has started. A caller who is no member sees no run.

## Pages

A page ends at the last whole row under 60,000 JSON characters, including its envelope; a row larger than that
comes alone. Follow `next` by sending the same `text` with it as `after` until it is null. A cursor belongs to one
operation and one text. A cursor of `queryTracker` is tied to the board's `revision` alone, so a run's step leaves it
valid; one of `queryPlans` is tied to the `revision` and to the `generation` of the running work, which its answer names
too. Once what it is tied to moved it is answered `PageChanged`, and the question is asked again from the start.

## Refusals

| Name | When | Named in the parameters |
|---|---|---|
| `QuerySyntax` | the text is outside the language, or past one of its bounds | `position`, `expected`, `found` |
| `QueryTooLong` | more than 4000 characters | `characters`, `most` |
| `UnknownView` | the operation has no such view | `view`, `views` |
| `UnknownColumn` | the view has no such column | `view`, `column`, `columns` |
| `WrongType` | a value or an operator does not fit the column's type | `view`, `column`, `expected`, `position` |
| `ViewUnavailable` | a view cannot be built now | `view`, `reason` |

Positions count characters of the text from 1.
