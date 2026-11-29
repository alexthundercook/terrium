# Contributing

Every chunk Terrium generates must be exactly the chunk vanilla generates from the same seed and
settings. A change is accepted only when it keeps that and does not make generation slower; a
change made for speed must also make it measurably faster. These are the rules for the code itself.

## Comments

- A comment says what vanilla computes at that point and why this code gives the same result:
  the invariant it relies on, or the vanilla method it replaces or hooks. It may also give a
  performance reason the code does not make obvious.
- A comment describes the code as it is. It does not tell how the code came about: no dates,
  versions of the change or what was tried before, no issue or pull request numbers, no
  measurements from one machine, no names of private tools or processes.
- Every mixin class has a class comment that names the vanilla class it targets and gives its
  parity argument: why the game computes exactly what it would without the mixin.

## Code

- Leave no experiment behind: no dead code, disabled alternatives, or debug counters and flags
  kept in case. One way of doing each thing.
- Match the surrounding code's naming and structure.
- A change is Java sources in the mod's package (`dev.terrium`) and edits to the resources
  already under `src/main/resources`; add no other kind of file.
