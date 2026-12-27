---
name: add-a-silence-rule
description: Add, change or remove a rule that keeps inline-fim quiet. Use when the plugin suggests somewhere it should not, when someone asks to suppress completions in a particular situation, or when adding a toggle to the "Stay silent when" settings group. Covers SilenceReason, Silence.kt, the settings toggle, the snapshot, the UI row, tests and the cache key.
---

# Add a silence rule

Six rules exist. Adding a seventh touches seven places, and two of them are easy
to miss in a way that produces a bug nobody traces back to this change.

Knowing when **not** to suggest is the product. A tool that suggests constantly
gets uninstalled; one that never suggests gets uninstalled faster. So a new rule
needs a reason you can state, and ideally a measurement -- see the `measure-it`
skill.

## Decide first: text or PSI?

| | Where it goes | What it can see |
| --- | --- | --- |
| Text rule | `textSilenceReason(text, caret, s)` | The characters. Fast, no parse |
| PSI rule | `psiSilenceReason(file, caret, s)` | The syntax tree. Needs a read action |

Prefer a text rule. PSI is accurate but costs a parse on every keystroke, and
`psiSilenceReason` already bails out early when both of its toggles are off --
keep that pattern, so a user who disables the PSI rules pays nothing.

## The seven places

1. **`SilenceReason`** in `Silence.kt` -- add the enum value. Telemetry records it
   automatically, so the name is what you will read in `suggestions.jsonl` later.
   Name it for the situation, not the mechanism.
2. **The rule itself** in `textSilenceReason` or `psiSilenceReason`. Gate it on its
   own toggle: `if (s.silenceWhatever && <condition>) return SilenceReason.WHATEVER`.
   Order matters -- the first matching rule wins, and that is the reason telemetry
   gets.
3. **`FimSettings.State`** -- `var silenceWhatever: Boolean = true`. Default on
   only if you are confident; a rule defaulting on is a rule most users never see.
4. **`State.snapshot()`** -- copy the new field. **This is one of the two easy
   misses.** `SettingsSnapshotTest` walks the fields reflectively and will fail by
   name if you forget, so the build catches it, but only if you run the tests
   properly (see below).
5. **`FimConfigurable`** -- a `row { checkBox("...").bindSelected(state::silenceWhatever) }`
   in the "Stay silent when" group. Phrase it as the situation the user recognises,
   not the rule's internals.
6. **`SilenceTest`** -- three tests: silent when the rule applies, speaks when it
   does not, and **the rule can be switched off**.
   That third one catches a toggle wired to nothing, and it is not the existing
   shape: of the six rules, only `silenceMidWord` has one. The other five have a
   checkbox whose off state no test exercises. Write yours, and consider adding
   one for whichever rule you are working next to.
7. **The README's "When it deliberately says nothing" section** -- the list is
   user-facing, and note that its closing line says how many of the rows are
   switchable, which a new row changes.

## The second easy miss: does your rule cache a negative?

Most rules return before the model is ever called, so nothing is cached. **The echo
rule is different** -- it fires after generation and caches an empty completion so
the position is not re-queried.

If your rule does the same, its toggle **must** go in the cache key in
`FimEngine.kt`. Otherwise turning the rule off keeps serving the cached empty, and
the rule stays in force after the user switches it off. That exact bug shipped for
months with `silenceEchoOfSuffix`. There is a test per setting in
`FimContextTest`'s cache section -- add one.

A rule that returns before generation needs none of this. Know which kind yours is.

## Verifying

```
./gradlew clean test --rerun-tasks
```

`--rerun-tasks` is not optional in this repo. Plain `./gradlew test` reports
`BUILD SUCCESSFUL` having run nothing, and a hook will tell you so. A new rule
whose tests "pass" in four seconds has not been tested.

Then check the rule fires on real code rather than only on fixtures:

```
./gradlew runIde
```

and watch the IDE log for `inline-fim` -- every silence logs its reason.

## Removing or loosening a rule

Same list in reverse, plus one thing: do not delete the `SilenceReason` value if
committed telemetry in `bench/sessions/` contains it. `accept_rate.py` reads those
files, and an unknown reason string is better than a parse that drops rows.
