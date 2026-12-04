# Rollback: search line in the Settings panel

🧪 VERIFYING — merged 2026-11-03 (option B, chosen by the maintainer). 2415 unit tests pass. OP9 (2.4.9-search1):
"contacts" → Calls to skip, 3 matches; "whatsapp" → Recording 4 + Calls to skip 1, other groups dimmed.

## What changed
- `SettingsSearchIndex` (row → strings it draws + everyday English words) was hand-built at first. Since 2.5.2 (N2-081) it is held to the
  code: `SettingsSearchIndexDriftTest` scans the Compose source and fails when a row's strings differ from what its code draws. It fails
  closed: a row function it cannot find, a function body it cannot read (even when another function of the same name reads fine) and
  calls left unfollowed at the depth limit all throw. The Python script is gone. `SettingsSearchTest` fails when a row has no entry.
  The mode row (Shizuku / Sui / standalone) has its own entry, `SettingsSearchIndex.MODE_ROW`, and shows first in the results when it
  matches. A section title ("Cleaning up") also finds the rows under it.
  🧪 VERIFYING (2.5.2): the drift test and the mode row are built and green; the OP9 run of 2026-12-01 confirmed that a search for
  "delete" shows its rows in place (tested by Claude, not confirmed by the owner). The section-title match is new and untested on a phone.
- `SettingsSearch`: normalize (case, accents), every word must match; texts in the app language + English.
- `SearchFiltered(name)` around every row call in `ScopedSettingsGroupBodies`; `SettingsSubHeader` and
  `SettingsDivider` hide while searching (`LocalSettingsSearchRows`).
- `ScopedSettingsContent`: search line on top; while it has text, all groups of ALL are searched; matches opened
  and narrowed, misses dimmed; footer hidden (the mode row shows when it matches). 4 strings (1 plural) × 15 locales.
- Known: a matching group's chevron does nothing during a search; rows a parent switch hides stay hidden.

## How to roll back
```
git revert -m 1 a36ad4b6
```
