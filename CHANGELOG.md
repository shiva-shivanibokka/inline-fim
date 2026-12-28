<!-- Keep a Changelog guide -> https://keepachangelog.com -->

# Inline FIM Changelog

## [Unreleased]

### Added

- Inline code completion from a local fill-in-the-middle model via Ollama,
  shown as grey text and accepted with Tab.
- Asymmetric context window around the caret (3000 chars before, 1000 after by
  default), snapped to line boundaries, except where that would reach the caret
  or pass it.
- Streaming with debounce, cancellation on the next keystroke, and an LRU cache
  of recent contexts.
- Silence rules: mid-word, inside strings and comments, line already complete,
  trailing text on the line, and suggestions that only echo the suffix. Each is
  individually configurable.
- Accept/dismiss telemetry written as JSONL, recording shape and outcome only --
  never source text or prompts.
- Model warm-up at project open, so the first keystroke does not pay the cold
  load.
- Settings panel under Tools for model, debounce, token and line caps, the
  context window on each side of the caret, and the silence rules.
- A notification when Ollama refuses or cannot be reached, naming the cause and
  the `ollama pull` to run. Shown once per distinct cause, not once per keystroke;
  the previous behaviour was silence, which looked identical to having nothing to
  suggest.
- GitHub Actions workflow running the tests, the plugin configuration check and
  the packaging build on every push.

### Removed

- `OllamaFim.lastPrompt`, a debugging leftover that held the last prompt -- up to
  4000 characters of the user's source -- on a process-wide singleton, and which
  nothing read.
