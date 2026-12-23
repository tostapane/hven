# Hven

An open-source Android app: a **private assistant that runs a small LLM entirely on-device** and can actually do things on the phone (reminders, calendar, notes, notifications), with no cloud and no dependency on Google services.

**Name:** Hven is the island where Tycho Brahe built Uraniborg and made the most precise observations of his era without a telescope. Simple instruments, maximum precision: a small model on a phone, made reliable.

## Goals

- **Reliability and speed** are the edge. Being less powerful than Google's assistant is fine; being flaky or slow is not.
- **vs PocketPal AI** (generic GGUF runner with a chat UI): curated, validated models, zero setup, and actions instead of just chat.
- **vs Google** (Gemini, AICore, AppFunctions, ADK for Android): independent, open models, works on de-Googled ROMs.

### Milestones

- **M0 — Skeleton:** a minimal app that builds and installs from the command line and runs on a physical device.
- **M1 — Inference:** load one model on-device and stream tokens to the UI.
- **M2 — Tool calls:** grammar-constrained tool calls for the chosen model, three tools (timer, alarm, calendar event), all through Intents.
- **M3 — Warm start:** prefill the system prompt and tool definitions at launch. Measure time-to-first-token with vs without.
- **M4 — First release (v0.1):** in-app model download, release build, an app a stranger can install and use.
- **M5 — Eval suite:** automated task set measuring tool-call success rate on a laptop, and time-to-first-token, tokens/sec and battery on real devices. Compare candidate models (Qwen3.5-2B vs Gemma 4 E2B) and pick the v1 model.
- **M6 — KV cache:** save and load prefix state to disk. Measure time-to-first-token with vs without.
- **M7 — More tools:** note, open app.
- **M8 — Assistant features:** keep the model warm in the background, read notifications, persistent memory.
- **Later:** model-specific kernels, GPU backend, NPU, AppFunctions backend, more validated models.

### Out of scope for now

Voice, iOS, cloud fallback, a generic model browser.

## Core principles

1. **KISS.** Everything is implemented in the simplest way that works and can be easily explained. If a design can't be explained simply, it's the wrong design.
2. **Few models, each fully validated.** Curated list only; no loading arbitrary models. Start with one, add more through the same validation pipeline.
3. **One config object per model.** Each ModelConfig implementation owns its GGUF selection, prompt template, sampling, tool-call format, parser and grammar.
4. **Persistent KV prefix cache.** The system prompt and tool definitions are prefilled once, saved to disk, and reloaded instantly. This attacks slow prefill, the main latency problem on phones.
5. **Grammar-constrained tool calls**, so the model can't emit malformed calls.
6. **Fully on-device.** No network except the one-time model download.
7. **Measure everything:** tool-call success rate, time-to-first-token, tokens/sec, battery.

## Platform constraints

- **Android first.** iOS does not allow cross-app actions by third-party apps.
- **AppFunctions** (Android 16+) is experimental, and calling other apps' functions needs `EXECUTE_APP_FUNCTIONS`, which is allowlisted on API 37+. Treat it as an optional future backend.
- Primary tool paths are Intents, ContentProviders (e.g. CalendarContract), NotificationListenerService, and AccessibilityService as a fallback.

## Tech stack

Every choice must follow KISS and be agreed on before any code depends on it. Agreed so far:

- **App:** Kotlin + Jetpack Compose.
- **Inference:** llama.cpp (C/C++, via the NDK), called from Kotlin through JNI. Later, hot paths get replaced by our own model-specific code.
- **Build:** Gradle + CMake.

Everything else gets decided when a milestone needs it.

## Structure

- `core/`: the assistant's logic, shared by the Android app and the laptop (Kotlin Multiplatform). Design:
  `../documentation/HVEN-ARCHITECTURE.md`.
  - `src/commonMain/kotlin/`: portable code, no Java or Android. `src/jvmMain/kotlin/`: shared code that needs Java.
  - `src/commonMain/resources/`: `tools.json`, which Hven owns, and one tool-call grammar per model family (`*.gbnf`), read at
    model load. Run `python3 scripts/grammar.py` to regenerate all three grammars and `python3 scripts/grammar.py --check` to
    verify them. Train Tycho will follow Hven after phone evaluation.
  - `./gradlew -Pportability :core:compileCommonMainKotlinMetadata :core:linuxX64Test` proves that `commonMain` doesn't need Java. Run it
    after changing `commonMain`. Ordinary builds skip it, because the first run downloads a 1.8 GB compiler.
  - The agent loop only knows `Model` (`Agent.kt`). Behind it, `LlamaModel.kt` loads the model and gets the system prompt ready,
    `ModelRun.kt` runs one message, and `LlamaEngine.kt` lists the C++ functions. Nothing else knows llama.cpp.
- `inference/`: the C++ (`hven.cpp`). `CMakeLists.txt` builds `libhven.so` with llama.cpp, for Android and for the laptop.
- `evaluation/`: everything for measuring models and phones. Design: `../documentation/HVEN-BENCHMARK.md`. Run the scripts from `hven/`.
  - `simulation/` (module `:simulation`): the made-up phone that tests and benchmarks use (`SimulatedPhone.kt`), from a file in `phones/`. The release app doesn't include it.
    `Phone.kt` in `core/` lists what a phone offers to the tools. The real one is `AndroidPhone.kt` in `app/`. Each chat gets one of the two
    when it starts (`startChat` in `ChatViewModel.kt`), and the tools (`Tools.kt` in `core/`) can't tell which.
  - `runner/` (module `:evaluation`): runs the agent on a laptop CPU with the simulated phone, without a screen.
    Build it with `./gradlew :evaluation:installDist`.
  - `gate/`: an experiment, a small BERT that decides which messages may use a tool (`gate.py`, `train.py`, its messages in `data.yaml`).
    Run `python3 evaluation/gate/gate.py --check` after changing the messages. Design: `../documentation/specs/act-gate.md`.
    `examples.yaml`: the example chats of `scenario_run.py --examples`. `plans/tuning.yaml` is for choosing a setup, `plans/final.yaml`
    only for its final check.
  - `scenarios/`, `phones/`, `plans/`, `sources/`: the public scenarios (YAML), the simulated phones they start from (JSON), lists of
    scenarios to run, and why every scenario is original. Runs go to `results/`, which Git ignores.
  - `scripts/`, on the laptop. They measure quality, never the phone's speed:
    - `scenario_run.py`: the benchmark. Runs scenarios on the laptop or, with `--phone`, on the phone, grades them and writes a report.
      `--check` tries the scenarios themselves without a model: run it after changing a scenario, a tool or a check. It needs PyYAML
      (`requirements.txt`). `scenarios.py` reads them, `scenario_checks.py` grades, `scenario_report.py` writes, and
      `test_scenarios.py` tries every check on wrong records.
      `--thinking cap:128` or `odds:32` limits the model's reasoning on the laptop (`Thinking.kt`, `inference/thinking.h`), only for experiments.
      `--after-action` limits only the reply after an action that worked; alone, the other replies stay unrestricted.
      `--tool-routing grouped|gateway` shows the tools through selectors (`Router.kt`, `tool_groups.json`), only for experiments.
      `--gpu --run DIR --deadline UNIX_TIME`: a CUDA build (`./gradlew -PnoApp -Pcuda=75 :evaluation:installDist`) in exactly
      that folder, starting no scenario after the deadline. `test_run.py` tries stopping and continuing without a model;
      `report_html.py` turns a report into one offline HTML file.
    - `../bench.ipynb`: the models chosen in its first cell, one after the other, each on all scenarios on a Kaggle T4, built from a pinned
      commit, one archive and report per model, resumable across sessions.
    - `laptop_test.py`: sends a case list to the runner and checks the answers.
    - `prompt_test.py`: compares the system prompts of `PromptVariant.kt` (A, B, C, and the tool lists F, G and I) with the same cases and seed for every model. Cases:
      `bench/prompts.jsonl`, results: `bench/prompts/`. The app uses A.
    - `parity_test.py`: runs the same scripted chats (`ScriptedChats.kt`, no model) on the laptop and on the phone, with the simulated storage
      and with SQLite, and compares every line. Run it after changing the tools or `Store.kt`.
  - `scripts/`, over adb on the debug app:
    - `speed_test.py`: 5 fixed cases (`bench/speed.jsonl`), ~7 min: first piece, tokens/s, heat. Spec: `../documentation/specs/speed-test.md`.
    - `quality_test.py`: 10 cases (`bench/quality.jsonl`), ~10 min: tool calls, math, knowledge, traps.
    - `bench.py`: the full benchmark: every case list (`bench/cases.jsonl`, `knowledge.jsonl`, `files.jsonl`) over many settings, resumable,
      one report. Spec: `../documentation/specs/bench.md`.
    - `fingerprint.py` and `../fingerprint/`: measures the phone's hardware ceilings (cores, memory, storage, kernel speed per format and
      core mix, heat) with a small program. Spec: `../documentation/specs/fingerprint.md`.
    - `phone.py`: the shared part: sends a message to Hven, waits for the answer, checks it.
- `bench/`: today's case lists, plans, results, reports and fingerprints. Local and gitignored, like `evaluation/results/`. Only public
  development scenarios will go into the repo. The frozen ones never do.
- `app/`: the Android app.
  - `src/main/kotlin/io/github/tostapane/hven/`: Kotlin sources.
    The chat is `ChatViewModel.kt` (what happens), `Reply.kt` (a reply in parts) and `ChatScreen.kt` with `Conversation.kt`,
    `Observatory.kt` and `Sheets.kt` (what you see). Colors and letters: `Theme.kt`. Design: `../documentation/HVEN-UI.md`.
  - `src/main/res/`: fonts and the two pictures of Uraniborg, which `scripts/drawing.py` makes from the website's drawing.
  - `src/main/AndroidManifest.xml`: app name, screens, permissions.
  - `src/test/`: unit tests that run on the laptop (`./gradlew test` runs these and the ones in `core/`).
- `scripts/push_model.sh`: copies a model file to the phone in resumable pieces and checks its SHA-256.
- `scripts/phone_temps.sh`: prints the phone's temperatures once.
- `gradle/libs.versions.toml`: every dependency version, in one place.
- `settings.gradle.kts`, `build.gradle.kts` and one `build.gradle.kts` per module: build config.
- `gradlew`, `gradle/wrapper/`: pinned Gradle; build with `./gradlew installDebug`.
- `AGENTS.md`: rules, structure and goals. Stable; no progress tracking here.
- `CLAUDE.md`: points to this file.
- `../documentation/TODO.md` tracks progress and open questions outside both repositories.

## Working rules

- **Discuss before implementing.** Design is a Socratic dialogue: the human proposes, the agent critiques and proposes alternatives, until the human fully understands the chosen approach. No code for a feature whose design hasn't been agreed.
- **Peers, not order-taking.** The agent writes most of the code and follows the human's final decisions, but it must say clearly when it thinks something is wrong, and why.
- **The human must understand all code.** Code nobody can explain doesn't get merged.
- **Avoid overengineering.** Build what the current milestone needs, nothing more.
- **Commits:** the human makes most commits. Before committing, the agent always asks; if the human says yes, the commit gets the agent's `Co-Authored-By` trailer, otherwise it carries no agent attribution.
- **Keep `../documentation/TODO.md` current** when something is done or a new gap appears.

## Code rules

- Pin dependency versions.
- Language-specific rules get added once the stack is chosen.

### Comments

Applies to new and changed code; existing comments get fixed only when their code is touched.

- Every comment is concise, clear and simple.
- **File header:** at the very top, what the file does. At most 4 lines; usually 2.
- **Functions:** one or two lines above each function.
- **Inside functions:** no comments, except a rare, very short one-liner.
- Short examples of a format (e.g. sample lines of generated text) are fine and don't count toward the limits.

## Dev environment

- Arch Linux, Neovim. Command-line toolchain for building; Android Studio is fine for testing and debugging.
- Android SDK platform-tools (`adb`) for installing, logs (`adb logcat`) and profiling (`simpleperf`, Perfetto, `adb shell dumpsys batterystats`). The rest of the toolchain follows the stack choice.
- Always test on a **physical device**; emulators are useless for performance.
