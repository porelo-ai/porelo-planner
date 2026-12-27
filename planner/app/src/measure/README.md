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
- **A call of several saves** takes the time drawn for one save and what more saves and other kinds add. What is
  measured, what is worked out and what is assumed stands under
  [the time of a shared call](#the-time-of-a-shared-call).
- **A time with nothing under way** is cut to five seconds.

### The time of a shared call

Measured at GitHub with the adapter's own calls, two rounds, each call on issues of its own, the mean time of the whole
call in ms:

| Kind | 1 save | 2 | 4 | 8 |
|---|---|---|---|---|
| Moves | 3548 | 3749 | 4079 | 4457 |
| Fields | 1696 | 1986 | 2388 | 2465 |
| Texts | 1998 | 3164 | 3967 | 4677 |
| Comments | 3134 | 3141 | 3849 | 6723 |
| Blockers | 3220 | 4002 | 4137 | 4493 |
| Closing with a reason | 2875 | 5709 | 8530 | 12206 |
| Reopening | 4274 | 5162 | 7081 | 11220 |

- **Worked out:** how much longer than with one save a call takes, as a share of the call with one: four texts take 0.99
  of it more. The replay adds that share of the day's median time of the kind, so three more texts add 9.5 s.
- **Assumed:** the share holds for the day's times too, which are longer than the measured ones. The longest times of
  the day hold a wait in the adapter, and a shared call meets such a wait once and not once for each save. So the share
  is taken of the median and not of the time drawn.
- **Several kinds in one call** take little longer than the slowest of them. Three rounds, the mean time of the call in
  ms: a text and fields 3396, a text and a move 3290, a text and blockers 3936, fields and a move 3385, a text, fields,
  a move and blockers 3659; in the same rounds alone, a text 2857, fields 3290, a move 2189, blockers 3058. The replay
  takes the slowest kind's time and 0.29 of that kind's median more, the most any of these mixes took over its slowest
  kind.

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
| A call's wait for its turn (`CommandRunner.CALL_WAIT`), not in the base | 60 s | 1200 s | The planner answers such a call as busy after 60 s; the replay lets it go on. The base has no such limit |
| A save's wait for the store's lock | 120 s | 2400 s | A save refused as busy after it is in no percentile |
| A read put off behind saves (`BoardTurns.READ_WITHIN`), not in the base | 60 s | 1200 s | A read may stand behind more saves than in the planner |
| The pause before a save is tried again (`CommandRunner.SHORTEST_WAIT`) | 1 s and more | 20 s and more | Only after a run that failed or a limit of the tracker, and the tracker here sets none |

The planner's own work, such as its computing and its files, is not shortened either, so it weighs twenty times as much
as in the planner.

What else the replay does not show:

- **The time a write is given** (90 s, not in the base) is passed to the tracker, which does not enforce it. The real
  adapter sends nothing more once it is over. Only the longest writes with a whole read of the board before them come
  near it.
- **No comment is written**: the replayed calls ask for none, and the replay's changes on GitHub are titles.
- **Reads of the project, its labels or its comments** take the tracker's line but no time of their own; reads of issues
  take the time measured that day.
- **The end of a queued save** is looked for every 5 ms of the machine's clock, which at 0.05 is 0.1 s of the day.
- **The refresh of what is held** between saves is off below the factor 1, on both sides.

The figures of two codes are compared only with the same load, factor, seed, walk and machine.

## Figures

Three codes were measured, each in ten runs. The figures of Base and Later are copied from their reports. The ten runs
of Last stand in two logs, one run and nine, so its figures over all ten are worked out from the lines of their calls,
by the rule of the report; for Later the same way gives the report's figures but for the last digit of some shares.

### What was measured

| | Base | Later | Last |
|---|---|---|---|
| Commit | `21e97727e` | `e157364f39d74dfc559ec6f1a645852d4f86123e` | `0f3e04c532ddfbc237707ee823aa1cf828948b8e` |
| What it is | before the saves' new order | the new order | the new order, with a queued batch's place taken on arrival |
| Factor, seed, walk | 0.05, 1, on | 0.05, 1, on | 0.05, 1, on |
| Runs | 10 | 10 | 10 |
| Machine: kind, processors, memory | virtual machine, 6, 12 GB | virtual machine, 6, 12 GB | virtual machine, 6, 12 GB |
| Machine load before and after the runs (1 minute) | 0.26 and 0.24 | 0.34 and 0.08 | 0.02 and 0.12 for the first run, 0.22 and 0.06 for the nine |

Other programs ran on the same computer for about two of the base's 125 minutes, in its third run. Its figures stay in.

Two runs of the same code lie within this spread, the lowest and highest of the runs:

| | Base | Later | Last |
|---|---|---|---|
| waited, median s | 9.5 to 14.6 | 9.4 to 9.8 | 9.1 to 9.4 |
| waited, 95 % s | 140.3 to 324.8 | 79.3 to 81.2 | 74.7 to 79.6 |
| confirmed, median s | 33.2 to 36.6 | 32.0 to 33.0 | 31.6 to 32.5 |
| confirmed, 95 % s | 158.0 to 334.8 | 91.9 to 100.5 | 91.5 to 96.2 |

### Per kind and in all

| figure | code | all | text | fields | blockers | issue | story | members | priority | many | states | moves | drop | resend |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| calls | Base | 834 | 346 | 91 | 75 | 198 | 27 | 7 | 2 | 5 | 58 | 12 | 10 | 3 |
| | Later | 834 | 346 | 91 | 75 | 198 | 27 | 7 | 2 | 5 | 58 | 12 | 10 | 3 |
| | Last | 834 | 346 | 91 | 75 | 198 | 27 | 7 | 2 | 5 | 58 | 12 | 10 | 3 |
| saved | Base | 768 (756 to 777) | 332 (326 to 335) | 67 (63 to 71) | 66 (65 to 68) | 198 | 27 | 7 | 1 | 5 | 52 (49 to 55) | 9 (7 to 10) | 4 (3 to 7) | 1 (0 to 1) |
| | Later | 781 (780 to 782) | 339 | 71 (71 to 72) | 69 | 198 | 27 | 7 | 1 | 5 | 49 (49 to 50) | 9 | 5 | 0 |
| | Last | 782 (780 to 784) | 339 | 71 (70 to 72) | 69 | 198 | 27 | 7 | 1 | 5 | 51 (50 to 52) | 9 | 5 | 0 |
| refused as changed | Base | 57 (45 to 63) | 17 (11 to 20) | 24 (20 to 28) | 7 (5 to 8) | 0 | 0 | 0 | 1 | 0 | 4 (2 to 7) | 2 (1 to 5) | 0 | 1 (0 to 1) |
| | Later | 43 (41 to 43) | 7 | 20 (19 to 20) | 4 | 0 | 0 | 0 | 1 | 0 | 9 (8 to 9) | 1 | 0 | 1 |
| | Last | 42 (40 to 43) | 7 | 20 (19 to 21) | 4 | 0 | 0 | 0 | 1 | 0 | 7 (6 to 8) | 1 | 0 | 1 (1 to 2) |
| refused as busy | Base | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 0 |
| | Later | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 0 |
| | Last | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 0 | 0 |
| waited longer than 60 s, saved or refused | Base | not recorded | not recorded | not recorded | not recorded | not recorded | not recorded | not recorded | not recorded | not recorded | not recorded | not recorded | not recorded | not recorded |
| | Later | 98 (85 to 101) | 32 (28 to 35) | 1 | 1 | 39 (32 to 40) | 14 | 0 | 0 | 1 | 7 (5 to 7) | 3 | 0 | 0 |
| | Last | 77 (71 to 79) | 27 (25 to 28) | 0 | 1 | 27 (23 to 28) | 14 | 0 | 0 | 1 | 4 | 3 | 0 | 0 |
| waited, median s | Base | 11.9 (9.5 to 14.6) | 23.5 (19.1 to 33.9) | 4.9 (2.6 to 7.5) | 2.7 (2.5 to 4.1) | 9.2 (5.3 to 13.2) | 26.5 (14.8 to 56.0) | 2.5 (0.9 to 3.7) | 0.2 (0.1 to 4.2) | 10.3 (2.6 to 29.6) | 4.0 (3.8 to 4.0) | 49.4 (34.6 to 68.4) | 0.1 (0.0 to 0.1) | 60.6 (59.6 to 92.1) |
| | Later | 9.5 (9.4 to 9.8) | 20.6 (19.3 to 21.5) | 4.5 (4.4 to 4.8) | 2.7 (2.6 to 2.9) | 8.1 (7.0 to 8.8) | 61.5 (61.3 to 62.0) | 2.5 | 1.8 (1.8 to 2.2) | 6.5 (6.3 to 8.1) | 3.8 (3.7 to 4.2) | 33.3 (33.1 to 33.8) | 0.1 (0.1 to 0.2) | - |
| | Last | 9.3 (9.1 to 9.4) | 18.1 (17.8 to 18.3) | 4.8 (3.8 to 6.0) | 2.8 (2.7 to 2.8) | 7.0 (6.0 to 7.8) | 61.7 (61.4 to 61.9) | 2.5 (1.8 to 2.6) | 1.8 (1.8 to 2.2) | 32.0 (30.1 to 32.2) | 3.9 (3.7 to 4.2) | 33.4 (32.9 to 35.6) | 0.1 (0.1 to 0.2) | - |
| waited, 95 % s | Base | 218.7 (140.3 to 324.8) | 281.5 (157.8 to 380.2) | 78.9 (39.5 to 154.3) | 36.2 (33.7 to 45.2) | 225.2 (133.0 to 314.5) | 334.1 (220.2 to 378.5) | 31.0 (7.6 to 43.6) | 0.2 (0.1 to 4.2) | 87.3 (25.2 to 163.0) | 209.8 (127.7 to 582.5) | 97.1 (57.2 to 135.5) | 0.1 | 60.6 (59.6 to 92.1) |
| | Later | 80.8 (79.3 to 81.2) | 68.1 (66.2 to 69.2) | 38.9 (38.6 to 55.4) | 26.7 (26.0 to 34.7) | 103.1 (92.3 to 105.9) | 132.8 (132.2 to 134.3) | 38.1 (37.9 to 38.4) | 1.8 (1.8 to 2.2) | 117.4 (117.2 to 117.6) | 34.5 (34.2 to 53.2) | 67.2 (67.0 to 68.8) | 0.2 (0.1 to 0.2) | - |
| | Last | 79.1 (74.7 to 79.6) | 67.1 (65.0 to 67.6) | 36.7 (34.9 to 40.1) | 28.0 (25.5 to 34.4) | 84.0 (78.5 to 87.9) | 133.3 (132.5 to 134.3) | 37.9 (37.5 to 38.1) | 1.8 (1.8 to 2.2) | 177.4 (117.3 to 177.6) | 64.6 (34.3 to 65.3) | 67.5 (67.2 to 69.5) | 0.2 (0.1 to 0.2) | - |
| waited, 99 % s | Base | 466.7 (305.6 to 658.5) | 521.0 (305.6 to 711.4) | 220.1 (85.1 to 682.4) | 56.0 (42.9 to 64.6) | 398.5 (254.3 to 549.6) | 453.7 (238.0 to 538.0) | 31.0 (7.6 to 43.6) | 0.2 (0.1 to 4.2) | 87.3 (25.2 to 163.0) | 376.8 (184.2 to 1055.8) | 97.1 (57.2 to 135.5) | 0.1 | 60.6 (59.6 to 92.1) |
| | Later | 123.6 (122.7 to 123.8) | 81.2 (80.8 to 81.3) | 81.3 (60.9 to 82.2) | 67.1 (66.9 to 67.4) | 137.8 (128.8 to 140.3) | 156.7 (156.4 to 157.4) | 38.1 (37.9 to 38.4) | 1.8 (1.8 to 2.2) | 117.4 (117.2 to 117.6) | 104.1 (104.0 to 104.6) | 67.2 (67.0 to 68.8) | 0.2 (0.1 to 0.2) | - |
| | Last | 123.7 (121.1 to 124.1) | 100.4 (80.5 to 100.8) | 56.7 (56.4 to 56.8) | 66.8 (66.6 to 67.2) | 125.3 (116.2 to 128.4) | 157.0 (156.6 to 157.5) | 37.9 (37.5 to 38.1) | 1.8 (1.8 to 2.2) | 177.4 (117.3 to 177.6) | 104.1 (104.0 to 104.3) | 67.5 (67.2 to 69.5) | 0.2 (0.1 to 0.2) | - |
| waited longest s | Base | 822.9 (533.6 to 1397.1) | 822.9 (533.6 to 1397.1) | 220.1 (85.1 to 682.4) | 56.0 (42.9 to 64.6) | 496.5 (288.6 to 902.7) | 453.7 (238.0 to 538.0) | 31.0 (7.6 to 43.6) | 0.2 (0.1 to 4.2) | 87.3 (25.2 to 163.0) | 376.8 (184.2 to 1055.8) | 97.1 (57.2 to 135.5) | 0.1 | 60.6 (59.6 to 92.1) |
| | Later | 156.7 (156.4 to 157.4) | 88.1 (87.7 to 88.2) | 81.3 (60.9 to 82.2) | 67.1 (66.9 to 67.4) | 144.3 (133.4 to 147.1) | 156.7 (156.4 to 157.4) | 38.1 (37.9 to 38.4) | 1.8 (1.8 to 2.2) | 117.4 (117.2 to 117.6) | 104.1 (104.0 to 104.6) | 67.2 (67.0 to 68.8) | 0.2 (0.1 to 0.2) | - |
| | Last | 177.4 (156.7 to 177.6) | 115.4 (87.5 to 115.8) | 56.7 (56.4 to 56.8) | 66.8 (66.6 to 67.2) | 128.4 (127.9 to 129.1) | 157.0 (156.6 to 157.5) | 37.9 (37.5 to 38.1) | 1.8 (1.8 to 2.2) | 177.4 (117.3 to 177.6) | 104.1 (104.0 to 104.3) | 67.5 (67.2 to 69.5) | 0.2 (0.1 to 0.2) | - |
| confirmed, median s | Base | 35.4 (33.2 to 36.6) | 37.7 (32.3 to 45.4) | 13.9 (12.3 to 17.7) | 14.3 (12.4 to 15.9) | 39.1 (38.0 to 44.5) | 66.4 (53.0 to 80.4) | 12.6 (12.5 to 13.5) | 11.7 (7.5 to 14.9) | 69.0 (53.0 to 96.2) | 30.2 (27.9 to 31.3) | 68.3 (42.3 to 79.0) | 0.1 (0.0 to 0.1) | 60.6 (59.6 to 92.1) |
| | Later | 32.7 (32.0 to 33.0) | 33.6 (33.0 to 34.2) | 14.4 (12.6 to 14.5) | 13.8 (13.4 to 14.7) | 39.1 (38.9 to 39.3) | 105.4 (105.2 to 105.9) | 12.4 (12.3 to 12.9) | 12.5 (7.8 to 12.5) | 69.9 (68.7 to 70.0) | 27.8 (27.7 to 28.0) | 42.5 (42.3 to 43.4) | 0.1 (0.1 to 0.2) | - |
| | Last | 31.8 (31.6 to 32.5) | 32.6 (31.8 to 32.9) | 15.1 (13.5 to 15.5) | 13.3 (12.9 to 14.7) | 38.8 (38.5 to 39.2) | 105.6 (105.3 to 105.9) | 12.4 (11.2 to 12.8) | 12.4 (6.5 to 12.5) | 74.2 (70.0 to 77.4) | 27.9 (27.5 to 28.2) | 42.6 (42.1 to 44.1) | 0.1 (0.1 to 0.2) | - |
| confirmed, 95 % s | Base | 232.6 (158.0 to 334.8) | 292.3 (167.6 to 392.8) | 92.0 (67.9 to 166.4) | 46.4 (43.4 to 57.2) | 245.6 (156.7 to 330.9) | 360.6 (246.5 to 410.7) | 43.2 (28.7 to 66.2) | 11.7 (7.5 to 14.9) | 115.0 (85.5 to 190.7) | 239.6 (151.1 to 590.7) | 104.3 (81.1 to 151.4) | 0.1 | 60.6 (59.6 to 92.1) |
| | Later | 97.9 (91.9 to 100.5) | 83.9 (82.9 to 85.7) | 59.9 (59.0 to 62.1) | 37.6 (36.9 to 49.8) | 118.3 (108.7 to 125.3) | 171.5 (170.9 to 173.0) | 60.7 (60.4 to 61.0) | 12.5 (7.8 to 12.5) | 145.5 (145.1 to 145.7) | 70.3 (70.2 to 70.8) | 83.3 (82.9 to 84.8) | 0.2 (0.1 to 0.2) | - |
| | Last | 95.7 (91.5 to 96.2) | 80.2 (79.4 to 84.0) | 58.8 (57.3 to 60.0) | 36.8 (36.4 to 49.3) | 99.1 (94.5 to 103.0) | 172.1 (171.3 to 173.0) | 60.4 (60.1 to 60.7) | 12.4 (6.5 to 12.5) | 205.5 (145.1 to 205.9) | 72.9 (70.3 to 73.6) | 83.4 (83.2 to 85.5) | 0.2 (0.1 to 0.2) | - |
| confirmed, 99 % s | Base | 476.2 (327.5 to 677.8) | 526.4 (331.7 to 732.5) | 244.2 (99.6 to 689.0) | 73.4 (62.7 to 76.8) | 415.9 (270.2 to 565.9) | 497.4 (271.0 to 552.7) | 43.2 (28.7 to 66.2) | 11.7 (7.5 to 14.9) | 115.0 (85.5 to 190.7) | 395.7 (208.5 to 1066.9) | 104.3 (81.1 to 151.4) | 0.1 | 60.6 (59.6 to 92.1) |
| | Later | 156.5 (152.1 to 156.6) | 92.9 (91.7 to 93.1) | 87.9 (78.8 to 88.9) | 71.8 (71.5 to 72.0) | 161.6 (151.5 to 164.4) | 185.3 (185.0 to 186.1) | 60.7 (60.4 to 61.0) | 12.5 (7.8 to 12.5) | 145.5 (145.1 to 145.7) | 130.5 (130.4 to 131.1) | 83.3 (82.9 to 84.8) | 0.2 (0.1 to 0.2) | - |
| | Last | 156.7 (151.1 to 157.2) | 110.8 (91.3 to 111.3) | 73.8 (68.0 to 79.2) | 71.5 (71.0 to 71.6) | 143.2 (141.2 to 147.0) | 185.7 (185.2 to 186.2) | 60.4 (60.1 to 60.7) | 12.4 (6.5 to 12.5) | 205.5 (145.1 to 205.9) | 130.7 (130.4 to 130.9) | 83.4 (83.2 to 85.5) | 0.2 (0.1 to 0.2) | - |
| share of waiting % | Base | 73.7 (67.3 to 78.7) | 84.2 (78.1 to 87.9) | 65.0 (50.3 to 75.6) | 45.7 (42.0 to 47.3) | 60.5 (49.1 to 66.8) | 71.1 (66.7 to 73.8) | 38.5 (15.1 to 49.5) | 1.4 (1.0 to 28.2) | 35.3 (19.8 to 52.6) | 65.1 (58.1 to 79.6) | 81.6 (73.3 to 85.2) | 100 (100.0 to 100) | 100 |
| | Later | 57.5 (56.9 to 57.8) | 65.9 (65.5 to 66.2) | 53.1 (51.1 to 53.8) | 44.3 (44.0 to 45.8) | 51.3 (49.1 to 51.6) | 67.6 (67.6 to 68.3) | 37.0 (36.8 to 37.6) | 14.6 (14.2 to 28.0) | 37.6 (37.6 to 38.0) | 30.9 (30.8 to 33.5) | 75.5 (75.4 to 76.0) | 100 (100.0 to 100) | - |
| | Last | 55.8 (55.3 to 56.3) | 64.6 (64.2 to 65.2) | 50.4 (49.8 to 51.7) | 43.8 (43.6 to 45.6) | 47.4 (45.6 to 47.7) | 67.7 (67.6 to 68.4) | 37.1 (35.7 to 37.4) | 14.5 (14.4 to 30.8) | 55.0 (47.4 to 55.1) | 31.8 (29.8 to 32.3) | 75.6 (75.5 to 76.3) | 100 | - |
| of it in the adapter's line % | Base | 0.0 | 0.0 | 0.0 | 0.0 | 0.0 | 0.0 | 0.0 | 0.0 | 0.0 | 0.0 | 0.0 | 0 | 0.0 (0 to 0.0) |
| | Later | 0.0 | 0.0 | 0.0 | 0.0 | 0.0 | 0.0 | 0.0 | 0.0 | 0.0 | 0.0 | 0.0 | 0 | - |
| | Last | 0.0 | 0.0 | 0.0 | 0.0 | 0.0 | 0.0 | 0.0 | 0.0 | 0.0 | 0.0 | 0.0 | 0 | - |
| adapter calls per save | Base | - | - | - | - | - | - | - | - | - | - | - | - | - |
| | Later | 1.4 | 1 | 1 | 2 | 2 | 2 | 1 | 1 | 1 | 2 | 2 | 0 | - |
| | Last | 1.4 | 1 | 1 | 2 | 2 | 2 | 1 | 1 | 1 | 2 | 2 | 0 | - |
| writes per save | Base | 1.0 | 1 | 1 | 1 | 1 | 1 | 1 | 1 | 1 | 1 | 1 | 0 | 0 |
| | Later | 1.0 | 1 | 1 | 1 | 1 | 1 | 1 | 1 | 1 | 1 | 1 | 0 | - |
| | Last | 1.0 | 1 | 1 | 1 | 1 | 1 | 1 | 1 | 1 | 1 | 1 | 0 | - |
| reads per save | Base | 0.5 | 0 | 0 | 1 | 1 | 1 | 0 | 0 | 0 | 1.0 (1 to 1.1) | 1.1 (1 to 1.3) | 0 | 1 (0 to 1) |
| | Later | 0.5 | 0 | 0 | 1 | 1 | 1 | 0 | 0 | 0 | 1 | 1 | 0 | - |
| | Last | 0.5 | 0 | 0 | 1 | 1 | 1 | 0 | 0 | 0 | 1 | 1 | 0 | - |

The codes differ in what their runs can tell:

- **"Waited longer than 60 s"** is not recorded for the base. It counts the calls the planner may have answered as busy
  where the replay lets them go on. On the base nothing gives up its wait for its turn, and its runs printed no wait of
  a single call.
- **The "at least" rows** appear only if a call was refused as busy, which none was.
- **"Refused as busy"** of the base is read from the list of how its calls ended, which its report has without a row.
- **"Adapter calls per save"** is the sum of the two rows below it; the report of the base has only those two.

The count of calls over 60 s is an upper bound: it holds queued `states` and `moves`, which wait in the outbox with no
caller waiting and are never refused as busy, and it takes the whole wait until the first write, of which the wait for
the turn is a part.

The calls neither saved nor refused as changed, nine or ten in each run of Later and Last, are the two blockers the
rules do not allow, the drops and the resend that found no save held, and one resend that stands in part.

### What the last repair changed

In the code of Later a queued batch of moves (`states`, `moves`) took its place in the order only once its moves were
judged, about 50 to 60 ms after its call arrived, while a save on the call takes its place on arrival. A later save of
the same issue that came in between was written first, and the batch was then held as changed though it came first: call
271 behind call 272 in every run. The base did the same in seven of its ten runs.

In the code of Last a batch takes its place on arrival. A test sends a later save while the batch is still judged, for
an agent's batch and for a window's confirmed moves, each with an edit, the fields of many, a board change and another
batch after it. All eight fail on the code before.

Last differs from Later in two more ways: the wait for the board's turn has its own name in the log, and the saves a
stop left waiting go before any new one after a restart, which the replay does not meet.

| Call, its wait in s | Later | Last |
|---|---|---|
| 271, a batch of moves | held as changed in all ten runs | saved in all ten, 2.3 to 3.3 |
| 272, fields of many | 0.9 to 2.6 | 30.1 to 32.2 |
| 310, a batch of 31 moves | held as changed in all ten runs | saved in eight, 69.3 to 69.9; held in two |
| 315, fields of many | 117.2 to 117.6 | 176.8 to 177.6 in those eight, 117.3 and 117.5 in the two |
| 326, fields of many | 6.3 to 10.3 | 30.8 to 37.7 |

**Better:** one or two batches more are saved, about 20 calls fewer wait longer than 60 s, and the new issues wait less,
84.0 s and not 103.1 s at 95 %.

**Worse: the fields of many (`many`) wait longer**, 32.0 s and not 6.5 s at the median, 177.4 s and not 117.4 s at 95 %.
With five calls in a run, three of them make these figures:

- **Call 272** came after call 271 and now waits until 271 is written, as it should.
- **Call 315** comes within 2.5 ms of call 310, as both wait for the issue call 309 makes. The one that arrives first
  goes first, and the other waits for all of its write.
- **Call 326** comes while the later of those two is still being written. In Later both had ended before it came.

Both figures are above the base's too, which were 10.3 s and 87.3 s. The longest wait of all is now call 315's, 177.4 s
and not 156.7 s.

**Also higher:** `states` at 95 %, 64.6 s and not 34.5 s, as call 310 is now among the saved ones, and `text` at 99 %,
100.4 s and not 81.2 s, as texts stand behind call 310's write in the runs that save it.

That the changed order causes these waits is inferred from the begin and end of the calls around them. A part comes from
the replay itself: its tracker draws the times of one kind one after another, so one more batch that is written gives
every later batch another time. How much that is was not measured.

### Refused as changed

In how many of the ten runs a call was refused or held as changed, and the last save before its end that wrote an item
it names. `-` stands for none.

| Save refused | Save that caused it | Base | Later | Last |
|---|---|---|---|---|
| call 24 (fields) | call 23 (text) | 10 | 10 | 10 |
| call 31 (blockers) | call 29 (text) | 10 | 10 | 10 |
| call 34 (fields) | call 32 (text) | 10 | 10 | 10 |
| call 37 (blockers) | call 32 (text) | 9 | - | - |
| call 38 (fields) | call 36 (text) | 6 | 10 | 10 |
| call 38 (fields) | call 40 (blockers) | 4 | - | - |
| call 40 (blockers) | call 36 (text) | 1 | - | - |
| call 41 (fields) | call 39 (text) | 4 | 10 | 10 |
| call 46 (blockers) | call 44 (fields) | 7 | - | - |
| call 47 (fields) | call 45 (text) | 8 | 10 | 9 |
| call 47 (fields) | call 48 (blockers) | 2 | - | - |
| call 48 (blockers) | call 45 (text) | 7 | - | - |
| call 48 (blockers) | call 47 (fields) | - | - | 1 |
| call 57 (moves) | no write this run knows | 1 | - | - |
| call 58 (moves) | no write this run knows | 3 | - | - |
| call 58 (moves) | call 63 (moves) | 1 | - | - |
| call 58 (moves) | call 68 (fields) | 1 | - | - |
| call 59 (moves) | call 67 (text) | 10 | - | - |
| call 63 (moves) | call 68 (fields) | 2 | - | - |
| call 64 (moves) | no write this run knows | 1 | - | - |
| call 65 (moves) | call 60 (text) | 7 | 10 | 10 |
| call 68 (fields) | call 58 (moves) | 4 | - | - |
| call 68 (fields) | call 63 (moves) | 1 | - | - |
| call 91 (fields) | call 92 (states) | 1 | - | - |
| call 92 (states) | call 86 (fields) | 1 | - | - |
| call 92 (states) | call 91 (fields) | 5 | 10 | 10 |
| call 95 (states) | call 94 (many) | - | 10 | 10 |
| call 98 (text) | call 94 (many) | 10 | 10 | 10 |
| call 102 (blockers) | call 94 (many) | 10 | 10 | 10 |
| call 103 (blockers) | call 94 (many) | 10 | 10 | 10 |
| call 132 (fields) | call 130 (text) | 8 | - | - |
| call 133 (fields) | call 131 (text) | - | 9 | 7 |
| call 141 (states) | call 138 (blockers) | 1 | - | - |
| call 144 (fields) | call 143 (text) | 10 | 10 | 10 |
| call 146 (text) | call 145 (states) | 5 | - | - |
| call 151 (text) | a change on GitHub itself | 10 | 10 | 10 |
| call 158 (fields) | call 157 (text) | 6 | - | - |
| call 159 (blockers) | call 158 (fields) | 4 | 10 | 9 |
| call 168 (fields) | call 167 (text) | 10 | 10 | 10 |
| call 170 (fields) | call 169 (text) | 5 | - | - |
| call 176 (fields) | call 175 (text) | 10 | 10 | 10 |
| call 179 (fields) | call 178 (text) | 6 | - | 5 |
| call 183 (text) | call 186 (fields) | 1 | - | - |
| call 184 (fields) | call 182 (text) | 5 | 10 | 10 |
| call 189 (blockers) | call 188 (text) | 5 | - | - |
| call 198 (resend) | call 107 (states) | 1 | 10 | 10 |
| call 198 (resend) | call 154 (fields) | 1 | - | - |
| call 228 (fields) | call 227 (text) | 4 | 10 | 10 |
| call 234 (priority) | call 233 (members) | 10 | 10 | 10 |
| call 265 (text) | call 268 (fields) | 1 | - | - |
| call 266 (text) | call 269 (fields) | 1 | - | - |
| call 267 (fields) | call 264 (text) | 7 | - | - |
| call 268 (fields) | call 265 (text) | 7 | - | - |
| call 269 (fields) | call 266 (text) | 5 | - | - |
| call 271 (states) | call 272 (many) | 7 | 10 | - |
| call 302 (text) | call 315 (many) | 3 | - | - |
| call 304 (text) | call 315 (many) | 1 | - | - |
| call 305 (text) | call 310 (states) | 1 | - | - |
| call 305 (text) | call 315 (many) | 3 | - | - |
| call 306 (text) | call 310 (states) | 1 | - | - |
| call 306 (text) | call 315 (many) | 1 | - | - |
| call 307 (text) | call 315 (many) | 1 | - | - |
| call 308 (text) | call 315 (many) | 1 | - | - |
| call 310 (states) | call 315 (many) | 3 | 10 | 2 |
| call 310 (states) | call 326 (many) | 2 | - | - |
| call 311 (text) | call 315 (many) | 5 | - | - |
| call 312 (text) | call 315 (many) | 3 | - | - |
| call 313 (text) | call 315 (many) | 3 | - | - |
| call 314 (text) | call 315 (many) | 5 | - | - |
| call 317 (text) | call 326 (many) | 1 | - | - |
| call 322 (text) | call 315 (many) | 5 | 10 | 10 |
| call 325 (fields) | call 326 (many) | 2 | - | - |
| call 327 (text) | call 310 (states) | 1 | - | - |
| call 327 (text) | call 315 (many) | 1 | - | - |
| call 327 (text) | call 326 (many) | 7 | 10 | 10 |
| call 329 (text) | call 326 (many) | 1 | - | - |
| call 339 (text) | call 341 (states) | 1 | - | - |
| call 340 (text) | call 341 (states) | 1 | - | - |
| call 341 (states) | call 339 (text) | 1 | - | - |
| call 341 (states) | call 340 (text) | 2 | 10 | 10 |
| call 344 (text) | call 341 (states) | 6 | 10 | 10 |
| call 348 (text) | call 353 (fields) | 1 | - | - |
| call 353 (fields) | call 348 (text) | 5 | - | - |
| call 359 (fields) | call 350 (text) | 2 | - | - |
| call 366 (fields) | call 363 (text) | 4 | - | - |
| call 370 (text) | call 373 (states) | 2 | - | - |
| call 371 (text) | call 373 (states) | 3 | - | - |
| call 373 (states) | call 370 (text) | 1 | - | 6 |
| call 373 (states) | call 371 (text) | 1 | 9 | 3 |
| call 400 (text) | call 405 (fields) | 3 | - | - |
| call 405 (fields) | call 400 (text) | 2 | - | - |
| call 443 (text) | call 447 (states) | 2 | - | - |
| call 447 (states) | call 443 (text) | 3 | 9 | 10 |
| call 451 (text) | a change on GitHub itself | 8 | 10 | 10 |
| call 451 (text) | call 455 (fields) | 2 | - | - |
| call 455 (fields) | call 451 (text) | 6 | - | - |
| call 463 (text) | call 466 (fields) | 4 | - | - |
| call 466 (fields) | call 463 (text) | 4 | 1 | - |
| call 474 (text) | call 477 (fields) | 2 | - | - |
| call 477 (fields) | call 474 (text) | 1 | 10 | 10 |
| call 498 (text) | call 501 (fields) | 1 | - | - |
| call 501 (fields) | call 498 (text) | 6 | - | - |
| call 516 (text) | call 526 (states) | 1 | - | - |
| call 519 (text) | call 534 (states) | 1 | - | - |
| call 521 (text) | call 534 (states) | 1 | - | - |
| call 524 (text) | call 537 (fields) | 1 | - | - |
| call 528 (text) | call 534 (states) | 2 | - | - |
| call 528 (text) | call 541 (fields) | 1 | - | - |
| call 529 (text) | call 534 (states) | 1 | - | - |
| call 531 (text) | call 534 (states) | 1 | - | - |
| call 532 (text) | call 534 (states) | 1 | - | - |
| call 534 (states) | call 518 (text) | 1 | - | - |
| call 534 (states) | call 523 (text) | 3 | - | - |
| call 534 (states) | call 524 (text) | 1 | - | - |
| call 534 (states) | call 529 (text) | 2 | - | - |
| call 534 (states) | call 532 (text) | 1 | - | - |
| call 534 (states) | call 537 (fields) | 1 | - | - |
| call 537 (fields) | call 534 (states) | 1 | - | - |
| call 541 (fields) | call 534 (states) | 3 | - | - |
| call 542 (text) | call 557 (states) | 1 | - | - |
| call 545 (text) | call 553 (states) | 1 | - | - |
| call 551 (text) | a change on GitHub itself | 10 | 10 | 10 |
| call 553 (states) | call 540 (text) | 1 | - | - |
| call 553 (states) | call 545 (text) | 1 | - | - |
| call 553 (states) | call 551 (text) | 1 | 10 | 10 |
| call 553 (states) | call 568 (fields) | 4 | - | - |
| call 557 (states) | call 542 (text) | 1 | - | - |
| call 557 (states) | call 547 (text) | 1 | - | - |
| call 560 (fields) | call 555 (text) | 1 | - | - |
| call 568 (fields) | call 553 (states) | 1 | - | - |
| call 582 (text) | call 584 (fields) | 2 | - | - |
| call 584 (fields) | call 582 (text) | 5 | - | - |
| call 618 (text) | call 621 (fields) | 1 | - | - |
| call 631 (fields) | call 629 (text) | 1 | - | - |
| call 633 (text) | call 635 (fields) | 4 | - | - |
| call 635 (fields) | call 633 (text) | 3 | 5 | 2 |
| call 636 (text) | call 639 (fields) | 2 | - | - |
| call 639 (fields) | call 636 (text) | 3 | - | - |
| call 644 (fields) | call 642 (text) | 2 | - | - |
| call 649 (text) | call 651 (fields) | 1 | - | - |
| call 679 (fields) | call 678 (text) | 4 | 1 | 10 |
| call 696 (text) | call 697 (fields) | 4 | - | - |
| call 697 (fields) | call 696 (text) | 6 | 10 | 10 |
| call 713 (fields) | call 712 (text) | 10 | 10 | 10 |
| call 727 (fields) | call 726 (text) | 10 | 10 | 10 |
| call 742 (fields) | call 740 (text) | 8 | 10 | 10 |
| call 743 (fields) | call 741 (text) | 3 | 10 | 10 |
| call 760 (blockers) | call 761 (states) | 1 | - | - |
| call 761 (states) | call 760 (blockers) | - | 10 | 10 |
| call 764 (text) | call 765 (fields) | 3 | - | - |
| call 765 (fields) | call 764 (text) | 5 | - | - |
| call 781 (fields) | call 780 (text) | 6 | 10 | 10 |
| call 795 (text) | call 796 (fields) | 5 | - | - |
| call 796 (fields) | call 795 (text) | 5 | 10 | 10 |
| call 805 (resend) | call 443 (text) | 1 | - | 1 |
| call 805 (resend) | call 451 (text) | 1 | - | - |
| call 805 (resend) | call 455 (fields) | 1 | - | - |
| call 830 (fields) | call 829 (text) | 1 | - | - |

### What the codes were checked for

The ten runs each of Later and Last, by the log of each of their calls:

| Check | Result |
|---|---|
| Every save stands once or was refused | Each of the 834 calls has one end in every run, and the writes per save are 1 for every kind that writes |
| Saves of one issue stand in the order they came | Of the 258 or 259 pairs (Later) and 256 to 261 pairs (Last) of saved calls of one run that name one item, the later one began first in none. A call on an issue that an earlier call makes is sent once that issue is there, and its times count from then. Calls held as changed are in no pair: see [what the last repair changed](#what-the-last-repair-changed) |
| No save waits for a save of another issue longer than the call under way | **It does not hold**, see below |

**A save waits for more than the call under way.** In both codes the board makes one save at a time, in the order the
saves come to it, so a save that comes while several wait has its turn after all of them:

| Per run, seconds of the day | Queued, Later | Queued, Last | On the call, Later | On the call, Last |
|---|---|---|---|---|
| Saves looked at | 63 to 64 | 64 | 721 to 722 | 719 to 721 |
| Waited behind further turns after the one under way | 14 | 11 to 13 | 287 to 297 | 241 to 253 |
| That further wait, median | 26.5 to 28.6 | 24.8 to 43.2 | 26.8 to 28.4 | 21.0 to 21.9 |
| That further wait, 95 % | 77.6 to 78.2 | 77.5 to 77.8 | 85.2 to 98.4 | 76.6 to 94.2 |
| That further wait, longest | 77.6 to 78.2 | 77.5 to 77.8 | 154.8 to 155.2 | 154.8 to 155.3 |
| Waited longer than the longest single call (84.3 to 84.7; Last 77.5) | 1 | 1 | 30 to 34 | 21 to 24 |

For Later these are inferred from each call's times, as its code names the wait for the board's turn together with the
waits for the planner's other locks; its column of the saves on the call is therefore an upper bound, and the two codes
are not compared by it. Last logs the wait for the turn by its own name:

| Wait for the board's turn, Last, per run | Queued saves | Saves on the call | All |
|---|---|---|---|
| Median | 0.0 | 6.4 to 6.8 | 5.7 to 6.2 |
| 95 % | 58.2 to 61.9 | 60.6 to 62.4 | 60.3 to 61.8 |
| Longest | 100.7 to 100.9 | 156.3 to 157.3 | 156.3 to 157.3 |
| Of it for the one call under way, 95 % | 17.2 to 21.7 | 27.2 to 28.2 | 27.2 to 27.6 |
| Of it for the one call under way, longest | 30.4 to 34.6 | 67.7 to 68.8 | 68.5 to 68.8 |

How much of the wait was for the one call under way is worked out from the ends of the other calls. The logged wait is
slightly too low: a save that gives its turn up and takes it again has only its last wait in the line.

## The two decisions

**Joining the saves that wait** into the next call, each planned, judged and answered by itself, is built: up to four
saves that are ready when a call ends share the next one.

- **Why:** 241 to 253 of about 720 saves on the call waited behind further turns in each run of the last code, at the
  median for 21.0 to 21.9 s and at most for 155 s.
- **What it gives:** five runs with either of two seeds and one save a call, and as many with up to four, but for one
  with the first seed that was stopped before its log was whole and is left out:

  | Confirmed, seconds of the day | First seed, one save a call | First, up to four | Second seed, one save a call | Second, up to four |
  |---|---|---|---|---|
  | Median | 32.2 (31.5 to 32.5) | 25.8 (25.4 to 26.1) | 37.1 (37.0 to 39.6) | 28.4 (27.1 to 28.7) |
  | 95 % | 94.6 (89.8 to 97.7) | 84.9 (84.7 to 85.8) | 141.7 (136.3 to 189.1) | 84.5 (82.0 to 87.8) |
  | 99 % | 155.2 (154.4 to 155.2) | 150.1 (149.0 to 150.4) | 259.6 (244.8 to 348.2) | 176.9 (173.6 to 177.7) |
  | Longest | 183.8 (183.7 to 205.3) | 183.8 (183.5 to 184.2) | 308.0 (280.8 to 388.1) | 215.4 (212.9 to 217.4) |

  No shared call took longer than the 90 s it is given. The two seeds ran on two machines, so they are not compared with
  each other.
- **What it costs:** some saves are confirmed later. By each save's median over its runs, with the first seed 425 of 781
  were sooner by more than half a second and 226 later, 64 of them by more than 10 s, 14 by more than 30 s and one by
  67.5 s, the most. With the second seed 438 of 784 were sooner and 248 later, 62 by more than 10 s, 11 by more than 30
  s and 64.3 s at the most. A part of that is chance: two pairs of runs with one save a call differ too, by more than 10
  s for 16 to 22 saves with the first seed and for 11 to 159 with the second. With the first seed more saves became
  later than that explains. The likely cause, not proven, is that the replay draws the times of a kind's calls in their
  order, so a save in another order of calls takes another time.
- **What stays alone:** a save that makes an item, so a lost answer of it is never taken for another's, and a task's
  result, for its size. No two saves share a call of which one writes what the other writes or its rules read.
- **What a lost answer costs:** each save of the call has an unknown end and is looked up by itself.

**Dividing the adapter's lock**, so that it makes calls of one board side by side.

- **For it:** the wait for the one call under way was 27.2 to 27.6 s at 95 % in the ten runs of the last code, far above
  the 5 s that speak for dividing it. The whole wait for the turn was 60.3 to 61.8 s at 95 %.
- **What bounds the gain:** writes begin at least a second apart, and no more than 80 issues and comments are made in a
  minute. So it helps reads beside writes and not writes beside writes. Half of all saves make one read of their own,
  the creates, the moves and the new blockers among them, and the first write after a create reads the whole board: the
  longest single calls, of 77 to 85 s, are such writes.
- **Prepared:** divide it for reads first. The order of the writes stays.

The measured wait speaks for dividing the lock.
