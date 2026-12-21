# Analysis

The analysis of a set of stories, in plain Java with no other module of the planner: an agent for each lane and
each whole-set reviewer the work rules name give findings, proposals and questions in the result format
`porelo-analysis-result-1`; the person accepts, rejects or discusses each point, answers the questions a block at a
time and accepts the analysis. Each accepted change forms a new revision that every agent reads anew, and the analysis
stops its agents at its end time or its usage bound until the person extends it or analyzes again.

It knows no Porelo, HTTP, Git or plan: the [app](../app/README.md) implements its ports (the agents' tasks, the board,
the issue writes, the journal), and a plan adds its order through the one seam `Extension`. Its rules are proven by
unit tests over fakes of those ports.
