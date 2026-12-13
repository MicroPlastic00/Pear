# Pear Assistant

Spoken requests for iOS, heard on Android and done in iOS, with no network. It is not Siri and
does not stand in for it: Siri's server side needs Apple's account, and its on-device
understanding models are Apple's and not on the device. Pear Assistant is its own small thing.

## What it does

- "Set a timer for one minute", "ustaw minutnik na pięć minut", "a timer for 90 seconds",
  "pół godziny", "an hour and a half": a running timer in the Clock's own list.
- "Open Calculator", "otwórz Pogodę", "launch App Store", "start Discord": the app, by the name
  under its icon (iOS's list), or by its Polish name for iOS's own apps.
- "Set a timer" with no length: it asks "For how long?" and listens again.

English and Polish: the chip on the panel switches; the default follows Android's language.

## How

| Piece | Where |
| --- | --- |
| Listening | `PearAssistant.java`: Android's `SpeechRecognizer` |
| Reading the request | `AssistantCommands.java` (plain Java; `tests/android/AssistantCommandsTest.java`) |
| Doing it in iOS | `guest/assistant/pear-assistantd.m`, a root daemon (`dev.pear.assistantd`, fwprep's job list) |
| Between them | `AssistantLink.java`: two FIFOs in the root, `/private/var/pear-assist-in` and `-out` |
| The panel | `AssistantOrb.java` (the animated orb), `AssistantSounds.java` (synthesized sounds) |
| Talking back | Android's text to speech, a voice that needs no network |

The recognizer is the platform's on-device one where the system names one
(`SpeechRecognizer.isOnDeviceRecognitionAvailable`). HyperOS names none, so Pear asks Google's
Speech Services (`com.google.android.tts`) by name: it recognizes on the phone from the offline
language packs it has, reports no online languages, and works in airplane mode. A missing pack
(`ERROR_LANGUAGE_UNAVAILABLE`) is downloaded once through the same service
(`triggerModelDownload`), which needs the network that one time.

The FIFOs are in Pear's private directory, so no other Android app reaches them; in iOS they
are root's. The daemon accepts only `OPEN <bundle id>`, `TIMER <seconds>`, `APPS` and `PROBE`.
Apps open through LaunchServices' workspace (as `idroid-installd` opens the clipboard app),
then FrontBoard's open-application service, then SpringBoardServices. Timers go to MobileTimer's
`MTTimerManager` (served by `mobiletimerd`, the Clock's own); where that fails the daemon opens
the Clock instead and says so, and `PROBE` writes the timer classes' methods to
`/private/var/pear-assistantd.log` (`run-as dev.pear.panel cat files/root/private/var/pear-assistantd.log`).

## Starting it

- The guest quick actions: the microphone button.
- Pear's icon on Android: touch and hold, Assistant.
- Android's assistant gesture (holding the power button, a corner swipe): Settings > Pear
  Assistant > make it Android's assistant, then pick Pear as the digital assistant app
  (`AssistActivity` handles `ACTION_ASSIST`).
- An icon on the iOS Home Screen: Settings > Pear Assistant > add its icon. It is the app-link
  launcher (`guest/applink`) asking for `:assistant` instead of an Android package.

Tapping beside the panel cancels it; tapping the trigger again while it listens stops listening.
