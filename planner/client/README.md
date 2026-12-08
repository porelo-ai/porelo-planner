# Client

How a program on the person's computer finds the planner and signs its calls, in plain Java with no dependency but
jspecify, so a native caller such as porelo-mcp takes it without a JSON library or reachability metadata of its own.
The planner's app uses the same code to check what callers send, so each form exists once in Java.

- `PlannerSockets` finds `porelo-planner/planner.sock` (the person's) and `tasks.sock` (the tasks') under the
  account's runtime directory (`XDG_RUNTIME_DIR`, else `/run/user/<uid>`), with the checks the window holds them to:
  every directory above them closed to other accounts, the folder and each socket the account's own, closed to all
  others and no link. It refuses with `NOT_RUNNING` when a socket is missing, `TOO_LONG` when a path cannot be a
  socket's address, and `REFUSED` for anything else.
- `PlannerClient` calls the planner over one of them: HTTP/1.1, one connection per call with `Connection: close` and
  `Host: localhost`, answers framed by length, by chunks or by the close, at most 16 MiB. A call that wrote nothing
  fails as `NotConnected`, one that wrote a byte and got no whole answer as `NoAnswer`. `run()` reads the 32 bytes
  of `GET /run` on the tasks' socket.
- `PlannerSignature` builds and reads the signed forms: a request under the token (`Porelo-Signature`), a request
  signed by a task's key (`Porelo-Task-Signature`, whose form ends with the SHA-256 of the 32 bytes `GET /run`
  answers, its Host `localhost`), an
  answer (`Porelo-Answer`) and a proof. A task's request form starts with the label
  `porelo-service-planner-task-request-1` and its SSH signature is made in the namespace `porelo-service-planner`,
  which Porelo builds from the service name `planner` that a project lists under its top-level key `signed`. Their
  fixed values are in `PlannerSignatureTest`; the window's tests hold its own forms to the same values.

Its native test, `ClientNativeTest`, runs with `-Pnative`.
