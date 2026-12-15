# Hven

Hven is an Android assistant that runs a language model on your phone. It works offline, without an account or Google Play services.

> Find a free hour on Friday afternoon and put “Fix the shelf” on my calendar.

Hven can check your calendars and book that hour. It can also set reminders, keep lists, search folders you choose and draft messages for you to send. [See all 48 tools](core/src/commonMain/resources/tools.json).

**Early development.** Models sometimes pick the wrong date or report success too soon. Hven asks before making calls or deleting notes, but it can add calendar events directly. Double-check important changes.

## Privacy

Hven asks for contact and calendar access when needed. Temporary chats neither read nor save memories. Apps you open through Hven may go online, including your browser for web searches.

The debug build saves adb test messages, replies and tool results in `test-answers.jsonl` on the phone. Chats you type stay out of that log.

## Run it on your phone

You’ll need Android 10 or later on a 64-bit ARM phone with dot product and FP16 support. Hven is developed on a Galaxy M35 with 6 GB of RAM.

Install JDK 21 and the Android SDK with platform tools, API 37, Build Tools 36.1.0, NDK 29.0.14206865 and CMake 3.31.6. Enable USB debugging and connect your phone.

Download [LFM2.5-8B-A1B Q2 (2.93 GB)](https://huggingface.co/unsloth/LFM2.5-8B-A1B-GGUF/blob/main/LFM2.5-8B-A1B-UD-Q2_K_XL.gguf) to `~/Downloads` and keep the original filename. Run these commands from the repository root with `ANDROID_HOME` set to your SDK directory.

```sh
git submodule update --init third_party/llama.cpp
./gradlew :app:installDebug

adb="$ANDROID_HOME/platform-tools/adb"
dir=/sdcard/Android/data/io.github.tostapane.hven/files
"$adb" shell mkdir -p "$dir"
"$adb" push "$HOME/Downloads/LFM2.5-8B-A1B-UD-Q2_K_XL.gguf" "$dir/"
```

Open Hven. The first launch can take several minutes. Later launches reuse the cached prompt.

## Inside the repo

The [Android app](app/) and [simulated phone](evaluation/simulation/) share the same [Kotlin agent and tools](core/). The [C++ inference layer](inference/) uses [llama.cpp](https://github.com/ggml-org/llama.cpp). [ModelConfig.kt](core/src/jvmMain/kotlin/io/github/tostapane/hven/ModelConfig.kt) lists the supported model files.

[MIT license](LICENSE). Model weights have their own licenses.
