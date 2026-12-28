---
name: measure-it
description: Run the inline-fim benchmarks and read the results. Use for any question about latency, time to first token, TTFT, completion quality, acceptance rate, throughput, model size, cache hit rate, or whether a change made the plugin faster or slower. Also use before claiming any number about this plugin's speed or quality.
---

# Measure it

Four scripts in `bench/` that measure something, plus `fim_window.py`, which
measures nothing: it is the single port of `FimEngine.buildContext` that the
other scripts import, and `python bench/fim_window.py` checks it against
`FimContextTest`'s fixtures. Run that after touching the window.

Each of the four answers a different question, and picking the wrong
one is how you end up with an honest number about the wrong thing -- which has
already happened in this repo once: a benchmark reported p50 210ms while real use
was 1567ms, because the benchmark never hit the line cap.

## Before anything: is Ollama up?

```
curl -s http://127.0.0.1:11434/api/tags
```

Nothing back means Ollama is not running, and every script below will fail in a
way that looks like a performance result. The scripts talk to Ollama directly --
they do not go through the plugin.

## Which script answers which question

| Question | Script | Needs Ollama |
| --- | --- | --- |
| How fast is the first token? | `latency.py` | yes |
| Are the completions any good? | `offline_eval.py` | yes |
| Which model size fits? | `throughput.py` | yes |
| What do real users accept? | `accept_rate.py` | **no** |

`accept_rate.py` reads a telemetry file, not the model. That is the only one whose
numbers come from real use.

## The commands

```
# Time to first token. --files is required, globs fine.
python bench/latency.py --files src/main/kotlin/dev/inlinefim/*.kt -n 50

# Completion quality against ground truth: cut a real line, ask for it back.
python bench/offline_eval.py --files src/main/kotlin/dev/inlinefim/*.kt -n 60 --show 8

# Tokens per second across model sizes.
python bench/throughput.py --files src/main/kotlin/dev/inlinefim/*.kt -n 12

# What was actually accepted, from a committed session or your own log.
python bench/accept_rate.py bench/sessions/session3-after-cancelfix.jsonl
python bench/accept_rate.py bench/sessions/session3-after-cancelfix.jsonl --by-language
```

Your own telemetry lands in `inline-fim/suggestions.jsonl` inside the IDE log
directory, written only while telemetry is enabled in Settings.

## Reading the results honestly

- **`-n` is a sample count, and the default is small.** 50 or 60 samples gives a
  p50 you can act on and a p95 you cannot. Do not report a p95 from a default run.
- **`--seed` is there so two runs are comparable.** Changing the seed and the code
  at once tells you nothing. Hold the seed when comparing.
- **Compare against the recorded numbers, not against nothing.** The README's
  "Measured latency", "Choosing the model" and "Completion quality" sections hold
  the baselines, and the three-session table holds the real-use ones. A run with
  no comparison is a number, not a result.
- **First run after a model change pays the load.** `keep_alive` is 30m in the
  plugin and 5m in `throughput.py`; a cold model shows up as a latency spike that
  is not about your change.
- **Everything already recorded came from one Windows laptop and one user, who
  wrote the code.** That is in the README too. Say it when quoting a number
  outward.

## The trap this repo already fell into

The benchmark measured first-token latency on prompts that returned short
completions. Real use hit the four-line cap on 83% of suggestions, so real p50 was
1567ms where the benchmark said 210ms. Both were honest; one measured the wrong
situation.

So: **when a latency answer matters, check `accept_rate.py` on real telemetry too**,
not just `latency.py`. A benchmark can be repeatable, correct, and about nothing
that happens.

`accept_rate.py` also separates stalls -- a time to first token over 1s, which is
a cold model or a queued request rather than the plugin -- and prints both p50s
again with them removed. One stall drags the p50 of a dozen samples around by
itself, so quote the stall count beside any p50 from a session this small. Those
three figures are the ones the README used to state without any script printing
them.

## Changing the window and expecting the bench to notice

It will not. The defaults live in `bench/fim_window.py` (and separately in
`throughput.py`, which does its own raw slicing on purpose), and none of the
scripts reads the plugin's settings. Sweeping the window means editing those two
files -- see CLAUDE.md. Giving them `--prefix-chars` / `--suffix-chars` flags is
the outstanding fix.
