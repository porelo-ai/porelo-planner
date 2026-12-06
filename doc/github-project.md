# Keeping a project in GitHub Issues

The planner can keep a project's stories and issues in a GitHub project.

## You want the planner to use your GitHub project

1. Put a file `planner.yml` beside the project's `project.yml` in its planning repository:

       tracker: {kind: github, project: <owner>/<number>}

   `<owner>/<number>` is the GitHub project, for example `porelo-ai/1`. To reach it through Porelo's installed GitHub
   adapter instead of GitHub's own API, name the adapter and the board's address:

       tracker: {kind: adapter, adapter: github, project: <owner>/<number>, board: https://github.com/orgs/<owner>/projects/<number>}

   The board's address lies on the forge of the project's own repository; another host is refused.
2. Give the project's `Status` field one option for each state of the project's workflow, in the workflow's order,
   the closed states such as Finished and Rejected included.
3. Turn off the project's built-in workflows "Item closed" and "Item reopened" under the project's *Workflows*: each
   sets a `Status` of its own and would write over the state the planner gave the item.
4. Add the planner's fields to the GitHub project: the single-select fields `Size`, `Risk` and `Worker`, and the
   number fields `Rank`, `Estimate`, `Minutes`, `VM minutes`, `Tokens` and `Stages`.
5. Make sure Porelo's vault holds a GitHub token for `https://github.com` that may read and write Issues and
   Contents on the repositories and Projects on the organization.
6. Open the board in the Porelo window. It shows the stories and issues; a field or a `Status` option the project
   lacks is named among the board's faults, for example "The project has no field Rank".

Stories need GitHub's issue type `Story`, which exists only on an organization's repositories.

## You want to know what stands where on GitHub

| On the board | On GitHub |
|---|---|
| A story | An issue of the type `Story` in the project's own repository |
| A story's issues | Its sub-issues, in their own repositories |
| A state | The project's field `Status` |
| Priority | The organization's issue field `Priority` |
| Size, risk, worker | The project's fields `Size`, `Risk`, `Worker` |
| What is true now | The issue's text, in sections such as *What must be true* and *Plan* |
| What each stage of work did | One comment per stage |
| An id such as `porelo-planner#12` | The repository and GitHub's issue number |

## You want to move an issue or close it with a reason

Move it on the board. The planner sets its `Status` on GitHub with your own login.

- **Moved to Finished**, its `Status` is Finished and GitHub closes the issue as completed.
- **Moved to Rejected**, its `Status` is Rejected and GitHub closes it as not planned.
- **With a reason**, the one sentence you give is written as a comment on the issue, for example
  `Rejected: the old form is no longer read`.

## You want to add an issue you made by hand on GitHub

1. Open the board. Issues of the project's repositories that are not on the GitHub project yet stand under
   "Issues not on the project".
2. Add the one you want. The planner puts it on the project in the workflow's first state, with the worker Manual,
   so no agent takes it before someone chooses one.

## You want to change a story's or an issue's text

Edit its title or one of its parts in the window: what an issue covers, *Why this size*, *What must be true*,
*Plan*, *Acceptance*, *Open questions*, *To be checked* and *Findings*, or a story's *What a user gains* and
*The test*. Every other part of the text, your own headings included, stays as it was.

Your agent can also write a story's first paragraph, which says what the story covers, and its *What must be true*,
with `setStoryText`. Neither can be removed again.

To change a section under your own heading or a loose paragraph between the issue's leading parts, ask your agent to
read `getIssueParts` and send `setIssueText` with the issue's version read. For example, the following edit renames a
decision heading where it stands and removes a filed note:

```json
{
  "sections": [{"heading": "Decided by the operator", "as": "Decided", "text": "Chosen."}],
  "paragraphs": [{"text": "Filed for later.", "now": null}]
}
```

The agent adds `seen` from the version read. To rewrite the note, it sends the new paragraph in `now`. Every other
byte stays as it was. A story's own section uses the same `sections` shape, including `as` to rename its heading.

## You see a warning on an item

A warning names the item and what to repair, for example "the code block opened in line 12 under Plan never
closes". Repair it on GitHub; the board shows the change at its next look. Some warnings hold the item: no work
starts on it until it is repaired.

An issue someone closed or reopened on GitHub without changing its `Status` stays in the state its `Status` names
and is warned. Closed under an open state, no work starts on it. Move it into a closed state, or set its `Status`
or its open state on GitHub, to set it right.

In detail: [stories and issues in GitHub Issues](github-issues.md).
