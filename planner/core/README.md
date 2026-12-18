# Core

The planning rules - story states, moves, work rules, the work proposal and reading rounds - in plain Java, over the
[store API](../store/api/README.md). It never depends on Spring or on a store's implementation, so its rules are proven
by unit tests over fakes.

It also decides which features of the computer the plans need and for how long
([how](../../doc/how-it-works.md#installation-and-plans)); taking the locks is the [app](../app/README.md)'s part.
