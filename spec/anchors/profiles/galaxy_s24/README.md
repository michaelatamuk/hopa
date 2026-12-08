# galaxy_s24 anchor profile

The default `spec/anchors/<app>/` data was captured on an emulator (Maps) and a
Huawei phone (Gmail). This phone (Samsung SM-S926B, Android 17, en-GB) differs in
two landmarks and one date format, so the same engine needed a few overrides.

This directory lists the device-specific overrides in one place for review:

- only the files that differ from the default are here;
- everything else is read from `spec/anchors/<app>/`;
- for the demo build these overrides are also applied to the default files in
  this branch. If the team prefers the defaults untouched, revert them there
  and keep this directory only;
- the app does not read profiles yet. `AnchorCatalog` has no profile parameter,
  so the files are inert until that lands.

## Overrides

| File | Difference | Why |
| --- | --- | --- |
| `maps/graph.json` | `s1` no longer requires `explore_tab_strip_button` | this Maps version removed it |
| `gmail/graph.json` | `s1` no longer requires the text `Search in mail` | this Gmail version says `Search in emails` |
| `gmail/app.json` | `collect` is capped at 10 rows / 1 scroll | recording-only; the default still reads the whole list |
| `calendar/app.json` | adds `events_today -> Gmail inbox` | the demo prompt used for the two-app video |

## What to review

1. Are the two landmark removals the right trade-off, or should they be
   alternatives instead of removals (the engine has no OR conditions today)?
2. Is a profile directory the right shape at all, or should the version
   differences be captured as separate graph states?
3. The Gmail cap changes product behaviour; it should probably not travel
   outside this profile.
