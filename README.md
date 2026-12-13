# Hven

Hven is a private Android assistant. It runs a small language model on your phone, without a cloud service,
an account or Google services. The goal is to make everyday actions fast and reliable on ordinary phones.

**Early development.** The app streams replies and can use 47 tools for timers, alarms, calendar events, contacts, communication, reminders, notes, lists, memories, notifications, calculations, phone status, settings, music, volume, apps, maps, web searches, files and sharing. You still need to install a model manually.
The models can pick the wrong action or values. Check the result in the app that opens.

## What works

- The clock app handles timers and alarms. Hven asks it to set them without leaving the chat, but can't check that it did. Timers can have a label and alarms can repeat on chosen weekdays.
  Hven can stop all ringing timers at once. To cancel a running timer or stop just one, it opens the clock's timers page.
  Android doesn't let Hven see or cancel timers itself.
- After you grant calendar access, Hven searches visible calendars and **saves new events directly**.
  If several calendars are writable, you choose one for the chat. Events can be timed, all-day or recurring, with a location.
  Hven can also find free time between them.
  Events in a synced calendar may sync through its provider.
- Edits and deletions require confirmation. Check the preview, especially for a recurring event.
  Edits apply to the series. Deletions can target one occurrence or the whole series.
- Find contacts by name. Hven asks for contacts access on demand. You review and save new contacts in
  the contacts app. Calls require phone permission and a separate confirmation showing the number.
- Hven opens drafts for you to review and send. SMS is the default. WhatsApp and Telegram use international
  numbers for direct chats. Signal opens a recipient picker. Email drafts open in the mail app.
  A recipient number or address must come from your messages or a contact lookup in this chat.
- Reminders ring as a notification, also after a restart, and can repeat on chosen weekdays. Notes, reminders and lists stay in Hven's private
  storage and are visible only through the chat. Uninstalling Hven deletes them. Editing or deleting notes and
  reminders requires confirmation.
- Hven remembers people, places, preferences and facts when you ask it to and confirm. They stay in its private storage
  after New chat, and Hven looks them up only when needed. Forgetting them also needs your confirmation.
  A saved person is linked to the contact you confirm, so "call mum" works, and so do "take me home" and a usual messaging app.
  **Menu → Memory** lists everything, to edit or delete it yourself. A **Temporary chat** doesn't use or save memories.
- Arithmetic, unit conversions, days until a date and the time in other cities are computed by code on the phone.
- Hven can open an installed app, show a place in your maps app or open a web search in your browser. Searches use
  DuckDuckGo. Hven itself stays offline and can't see the results.
- Hven can report the battery, Wi-Fi, Bluetooth, do not disturb, volume and free storage, and switch the flashlight.
  For Wi-Fi, Bluetooth and other settings it opens the right page and you make the change.
- Hven can play, pause and skip in the current media player, change the media volume and ask a music app to play a search.
  It can't see whether the player reacted.
- Hven can read your current notifications if you turn on notification access in Android's settings. It connects only
  when you ask, then disconnects, and doesn't store them. After reading them it takes no action until your next message.
- Use **Menu → Folders** to share folders through Android's picker. Hven keeps read-only access across restarts.
  Search returns up to five matches. Hven can read the first 2,000 characters of a `.txt` or `.md` file,
  and open any found file in the app that shows it.
- Hven can share a found file or a text through Android's share menu. You pick the app and recipient. Hven can't see
  whether it was sent.
- You can share text and links from other apps into Hven, then say what to do with them. A link gives Hven only the
  address, not the page. From then until **New chat**, Hven shows you every action and waits for your approval,
  because text from others can contain hidden instructions.
- Hven can make up to ten tool calls per message. For example, it can search for an invoice, read it and
  answer a question about the total. It goes on after you confirm an action, and stops if you say no or when another app opens.
- The app reads the system prompt and tools at startup. **New chat** restores a copy held in memory.
  The context limit is 16,384 tokens, including the prompt, tool results and replies. In a long chat Hven forgets the
  oldest messages, says so, and goes on. They stay on screen.

## Build and run

Use a physical Android 10+ phone with a 64-bit ARM CPU supporting dot product and FP16 arithmetic.
The development phone is a Galaxy M35 with 6 GB RAM. Memory use varies by model.

Use JDK 21 and the Android SDK with `platform-tools`, `platforms/android-37.0`, `build-tools/36.1.0`,
`ndk/29.0.14206865` and `cmake/3.31.6`. Connect the phone over adb, then run from this checkout.

```sh
export ANDROID_HOME="$HOME/Android/Sdk"
git submodule update --init third_party/llama.cpp
./gradlew test installDebug
```

The current development default is LFM2.5-8B-A1B UD-Q2_K_XL with thinking allowed. Place the GGUF
under its exact filename in the app's external files directory before opening Hven.

```sh
dir=/sdcard/Android/data/io.github.tostapane.hven/files
"$ANDROID_HOME/platform-tools/adb" shell mkdir -p "$dir"
"$ANDROID_HOME/platform-tools/adb" push "$HOME/models/LFM2.5-8B-A1B-UD-Q2_K_XL.gguf" "$dir/"
```

The debug build also supports Qwen3.5-2B, Gemma 4 E2B and other LFM configurations.
[ModelConfig.kt](core/src/jvmMain/kotlin/io/github/tostapane/hven/ModelConfig.kt) lists the model keys.
The release model is still open.

**Debug privacy.** The debug build saves test messages sent through adb, their replies and tool results in
`test-answers.jsonl` in that directory. Chats you type are not saved, and a test message after one
starts a new chat. Use test data. Starting a new chat leaves the log on disk.
The benchmark scripts use local case files and fixtures that are excluded from the repository.

## License

[MIT](LICENSE)
