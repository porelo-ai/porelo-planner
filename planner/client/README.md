# Client

How a program on the person's computer finds the planner and signs its calls, in plain Java with no dependency but
jspecify, so a native caller such as porelo-mcp takes it without a JSON library or reachability metadata of its own.
The planner's app uses the same code to check what callers send, so each form exists once in Java.

- `PlannerAddress` reads `porelo-planner/planner.json` under the account's runtime directory, with the checks the
  window holds it to: every directory above it closed to other accounts, the file the account's own, not readable by
  others and no link. It refuses with `NOT_RUNNING` when there is no file and `REFUSED` for anything else; no message
  shows the token.
- `PlannerSignature` builds and reads the signed forms: a request under the token (`Porelo-Signature`), a request
  signed by a task's key (`Porelo-Task-Signature`, whose form ends with the digest of the planner run's token), an
  answer (`Porelo-Answer`) and a proof. A task's request form starts with the label
  `porelo-service-planner-task-request-1` and its SSH signature is made in the namespace `porelo-service-planner`,
  which Porelo builds from the service name `planner` that a project lists under its top-level key `signed`. Their
  fixed values are in `PlannerSignatureTest`; the window's tests hold its own forms to the same values.

Its native test, `ClientNativeTest`, runs with `-Pnative`.
