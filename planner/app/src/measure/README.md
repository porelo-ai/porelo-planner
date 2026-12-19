# Measuring the busiest day's saves

The replay sends the writing calls of the planner's busiest day to the planner's own code at their recorded distances
and tells, per kind of save and in all, how long a save waited and when it was confirmed. It runs on the JVM over the
board of real size in memory; no call reaches GitHub or a person's board.

## Running it

From the repository's root, with nothing else running on the machine:

```
./mvnw -s settings.xml -Pmeasure -pl planner/app -am -Dtest=BusiestDayReplayTest \
    -Dsurefire.failIfNoSpecifiedTests=false -Dreplay.factor=0.05 -Dreplay.runs=10 \
    -Dreplay.label=<commit> verify
```

| Property | Without it | What it sets |
|---|---|---|
| `replay.factor` | 0.05 | What every recorded distance and every time of the tracker is multiplied by |
| `replay.runs` | 5 | How many runs; ten give the spread |
| `replay.walk` | true | Whether the first write after a create reads the whole board, as the adapter did that day |
| `replay.seed` | 1 | The seed of everything drawn |
| `replay.calls` | all | How many of the calls, from the first; fewer only to try the replay |
| `replay.label` | not named | The name of the code measured |
| `replay.hold` | none | The absolute path of a file: after each run the replay waits while it exists |

Each run's begin and end stand in the log in UTC, then one line for each of its calls, then the report over all runs so
far. The report gives each figure as the median of the runs with their lowest and highest value in brackets.

## What is replayed

- **The load** is [`busiest-day.txt`](../test/resources/busiest-day.txt): the distance, the kind and the running item
  numbers of each call, with no title, text, id or name. Its head says what is drawn by rule because the journal does
  not hold it. `BusiestDayTest` refuses a line that holds anything else.
- **The tracker** answers one call at a time and takes the times the adapter took that day, drawn with the seed. It
  begins writes at least a second apart and makes at most 80 new issues and comments a minute.
- **A time with nothing under way** is cut to five seconds.

## What the figures mean

All times are those of the day: the measured time divided by the factor. Of an even number of runs, the median is the
higher of the two in the middle; within one run it is the lower of the two.

| Row | Meaning |
|---|---|
| waited | From the call until the tracker began its first write. The median, 95 % and 99 % are over the saved calls alone: one refused as changed, held or refused otherwise is in none of them, so the counts of saved and refused calls are read beside them |
| waited longest | The oldest waiting save of a run |
| confirmed | From the call until its save was confirmed; for a queued move, its end in the outbox and not the answer |
| share of waiting % | How much of the time until the save was confirmed was waiting |
| of it in the adapter's line % | How much of that time its calls stood at the tracker before they began: behind another call, and in the pauses the tracker itself makes between writes |
| adapter calls per save | Calls to the adapter, writes and reads. The requests the adapter sends to GitHub are not seen here |
| refused as changed | Calls refused because an item had changed; the report names the save of the same run that caused each |
| refused as busy | Calls that gave up their wait for their turn |
| waited longer than 60 s, saved or refused | See the first wait below |
| waited, at least | Only where a call was refused as busy: the waits with such calls counted at the time they had waited until the refusal. They would have waited longer still |

## Waits no factor shortens

These run on the machine's clock. At the factor 0.05 each is twenty times as long in the day's time.

| Wait | Real planner | In the replay at 0.05 | What it does to the figures |
|---|---|---|---|
| A call's wait for its turn (`CommandRunner.CALL_WAIT`), later figures only | 60 s | 1200 s | The planner answers such a call as busy after 60 s; the replay lets it go on. The base has no such limit |
| A save's wait for the store's lock | 120 s | 2400 s | A save refused as busy after it is in no percentile |
| A read put off behind saves (`BoardTurns.READ_WITHIN`), later figures only | 60 s | 1200 s | A read may stand behind more saves than in the planner |
| The pause before a save is tried again (`CommandRunner.SHORTEST_WAIT`) | 1 s and more | 20 s and more | Only after a run that failed or a limit of the tracker, and the tracker here sets none |

The planner's own work, such as its computing and its files, is not shortened either, so it weighs twenty times as much
as in the planner.

What else the replay does not show:

- **The time a write is given** (90 s, later figures only) is passed to the tracker, which does not enforce it. The real
  adapter sends nothing more once it is over. Only the longest writes with a whole read of the board before them come
  near it.
- **No comment is written**: the replayed calls ask for none, and the replay's changes on GitHub are titles.
- **Reads of the project, its labels or its comments** take the tracker's line but no time of their own; reads of issues
  take the time measured that day.
- **The end of a queued save** is looked for every 5 ms of the machine's clock, which at 0.05 is 0.1 s of the day.
- **The refresh of what is held** between saves is off below the factor 1, on both sides.

Base and later figures are compared only with the same load, factor, seed, walk and machine.

## Figures

A cell marked `TO MEASURE` has no figure yet. Each figure is copied from the report, never worked out from another.

### What was measured

| | Base | Later |
|---|---|---|
| Commit | `21e97727e` | TO MEASURE |
| Factor, seed, walk | 0.05, 1, on | TO MEASURE |
| Runs | 10 | TO MEASURE |
| Machine: kind, processors, memory | virtual machine, 6, 12 GB | TO MEASURE |
| Machine load before and after the runs | 0.26 and 0.24 (1 minute) | TO MEASURE |

Other programs ran on the same computer for about two of the base's 125 minutes, in its third run. Its figures stay in.

Two runs of the same code lie within this spread, the lowest and highest of the runs:

| | Base | Later |
|---|---|---|
| waited, median s | 9.5 to 14.6 | TO MEASURE |
| waited, 95 % s | 140.3 to 324.8 | TO MEASURE |
| confirmed, median s | 33.2 to 36.6 | TO MEASURE |
| confirmed, 95 % s | 158.0 to 334.8 | TO MEASURE |

### Base, per kind and in all

| figure | all | text | fields | blockers | issue | story | members | priority | many | states | moves | drop | resend |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| calls | 834 | 346 | 91 | 75 | 198 | 27 | 7 | 2 | 5 | 58 | 12 | 10 | 3 |
| saved | 768 (756 to 777) | 332 (326 to 335) | 67 (63 to 71) | 66 (65 to 68) | 198 | 27 | 7 | 1 | 5 | 52 (49 to 55) | 9 (7 to 10) | 4 (3 to 7) | 1 (0 to 1) |
| refused as changed | 57 (45 to 63) | 17 (11 to 20) | 24 (20 to 28) | 7 (5 to 8) | 0 | 0 | 0 | 1 | 0 | 4 (2 to 7) | 2 (1 to 5) | 0 | 1 (0 to 1) |
| refused as busy | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 0 |
| waited longer than 60 s, saved or refused | not recorded | not recorded | not recorded | not recorded | not recorded | not recorded | not recorded | not recorded | not recorded | not recorded | not recorded | not recorded | not recorded |
| waited, median s | 11.9 (9.5 to 14.6) | 23.5 (19.1 to 33.9) | 4.9 (2.6 to 7.5) | 2.7 (2.5 to 4.1) | 9.2 (5.3 to 13.2) | 26.5 (14.8 to 56.0) | 2.5 (0.9 to 3.7) | 0.2 (0.1 to 4.2) | 10.3 (2.6 to 29.6) | 4.0 (3.8 to 4.0) | 49.4 (34.6 to 68.4) | 0.1 (0.0 to 0.1) | 60.6 (59.6 to 92.1) |
| waited, 95 % s | 218.7 (140.3 to 324.8) | 281.5 (157.8 to 380.2) | 78.9 (39.5 to 154.3) | 36.2 (33.7 to 45.2) | 225.2 (133.0 to 314.5) | 334.1 (220.2 to 378.5) | 31.0 (7.6 to 43.6) | 0.2 (0.1 to 4.2) | 87.3 (25.2 to 163.0) | 209.8 (127.7 to 582.5) | 97.1 (57.2 to 135.5) | 0.1 | 60.6 (59.6 to 92.1) |
| waited, 99 % s | 466.7 (305.6 to 658.5) | 521.0 (305.6 to 711.4) | 220.1 (85.1 to 682.4) | 56.0 (42.9 to 64.6) | 398.5 (254.3 to 549.6) | 453.7 (238.0 to 538.0) | 31.0 (7.6 to 43.6) | 0.2 (0.1 to 4.2) | 87.3 (25.2 to 163.0) | 376.8 (184.2 to 1055.8) | 97.1 (57.2 to 135.5) | 0.1 | 60.6 (59.6 to 92.1) |
| waited longest s | 822.9 (533.6 to 1397.1) | 822.9 (533.6 to 1397.1) | 220.1 (85.1 to 682.4) | 56.0 (42.9 to 64.6) | 496.5 (288.6 to 902.7) | 453.7 (238.0 to 538.0) | 31.0 (7.6 to 43.6) | 0.2 (0.1 to 4.2) | 87.3 (25.2 to 163.0) | 376.8 (184.2 to 1055.8) | 97.1 (57.2 to 135.5) | 0.1 | 60.6 (59.6 to 92.1) |
| confirmed, median s | 35.4 (33.2 to 36.6) | 37.7 (32.3 to 45.4) | 13.9 (12.3 to 17.7) | 14.3 (12.4 to 15.9) | 39.1 (38.0 to 44.5) | 66.4 (53.0 to 80.4) | 12.6 (12.5 to 13.5) | 11.7 (7.5 to 14.9) | 69.0 (53.0 to 96.2) | 30.2 (27.9 to 31.3) | 68.3 (42.3 to 79.0) | 0.1 (0.0 to 0.1) | 60.6 (59.6 to 92.1) |
| confirmed, 95 % s | 232.6 (158.0 to 334.8) | 292.3 (167.6 to 392.8) | 92.0 (67.9 to 166.4) | 46.4 (43.4 to 57.2) | 245.6 (156.7 to 330.9) | 360.6 (246.5 to 410.7) | 43.2 (28.7 to 66.2) | 11.7 (7.5 to 14.9) | 115.0 (85.5 to 190.7) | 239.6 (151.1 to 590.7) | 104.3 (81.1 to 151.4) | 0.1 | 60.6 (59.6 to 92.1) |
| confirmed, 99 % s | 476.2 (327.5 to 677.8) | 526.4 (331.7 to 732.5) | 244.2 (99.6 to 689.0) | 73.4 (62.7 to 76.8) | 415.9 (270.2 to 565.9) | 497.4 (271.0 to 552.7) | 43.2 (28.7 to 66.2) | 11.7 (7.5 to 14.9) | 115.0 (85.5 to 190.7) | 395.7 (208.5 to 1066.9) | 104.3 (81.1 to 151.4) | 0.1 | 60.6 (59.6 to 92.1) |
| share of waiting % | 73.7 (67.3 to 78.7) | 84.2 (78.1 to 87.9) | 65.0 (50.3 to 75.6) | 45.7 (42.0 to 47.3) | 60.5 (49.1 to 66.8) | 71.1 (66.7 to 73.8) | 38.5 (15.1 to 49.5) | 1.4 (1.0 to 28.2) | 35.3 (19.8 to 52.6) | 65.1 (58.1 to 79.6) | 81.6 (73.3 to 85.2) | 100 (100.0 to 100) | 100 |
| of it in the adapter's line % | 0.0 | 0.0 | 0.0 | 0.0 | 0.0 | 0.0 | 0.0 | 0.0 | 0.0 | 0.0 | 0.0 | 0 | 0.0 (0 to 0.0) |
| writes per save | 1.0 | 1 | 1 | 1 | 1 | 1 | 1 | 1 | 1 | 1 | 1 | 0 | 0 |
| reads per save | 0.5 | 0 | 0 | 1 | 1 | 1 | 0 | 0 | 0 | 1.0 (1 to 1.1) | 1.1 (1 to 1.3) | 0 | 1 (0 to 1) |

### Later, per kind and in all

| figure | all | text | fields | blockers | issue | story | members | priority | many | states | moves | drop | resend |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| calls | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE |
| saved | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE |
| refused as changed | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE |
| refused as busy | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE |
| waited longer than 60 s, saved or refused | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE |
| waited, median s | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE |
| waited, 95 % s | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE |
| waited, 99 % s | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE |
| waited longest s | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE |
| waited, 95 %, at least s | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE |
| waited, 99 %, at least s | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE |
| waited longest, at least s | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE |
| confirmed, median s | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE |
| confirmed, 95 % s | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE |
| confirmed, 99 % s | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE |
| share of waiting % | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE |
| of it in the adapter's line % | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE |
| adapter calls per save | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE |
| writes per save | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE |
| reads per save | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE | TO MEASURE |

The code of the base and the later code differ in what their runs can tell:

- **"Waited longer than 60 s"** exists for the later figures alone. It counts the calls the planner may have answered
  as busy where the replay lets them go on. On the base nothing gives up its wait for its turn, and its runs printed no
  wait of a single call, so the count is not recorded there.
- **The "at least" rows** exist for the later figures alone, and only if a call was refused as busy.
- **"Refused as busy"** of the base is read from the list of how its calls ended, which its report has without a row.
- **"Adapter calls per save"** is the sum of the two rows below it; the report of the base has only those two.

The count of calls over 60 s is an upper bound: it holds queued `states` and `moves`, which wait in the outbox with no
caller waiting and are never refused as busy, and it takes the whole wait until the first write, of which the wait for
the turn is a part.

### Refused as changed

| | Save refused | Save that caused it | Runs |
|---|---|---|---|
| Base | TO MEASURE | TO MEASURE | TO MEASURE |
| Later | TO MEASURE | TO MEASURE | TO MEASURE |
