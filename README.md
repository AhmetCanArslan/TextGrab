# TextGrab

Select, copy and translate the text of anything on your Android screen, like
iOS Live Text or Circle to Search. Recognition runs on your device and needs
no Google Play services.

<p align="center">
  <a href="https://play.google.com/store/apps/details?id=com.arslan.textgrab">
    <img alt="Get it on Google Play" src="https://play.google.com/intl/en_us/badges/static/images/badges/en_badge_web_generic.png" width="250" />
  </a>
</p>

<p align="center">
  <a href="https://www.buymeacoffee.com/ahmetcanarslan">
    <img src="https://cdn.buymeacoffee.com/buttons/v2/default-yellow.png" alt="Buy Me A Coffee" width="220" />
  </a>
</p>

| Capture any screen | Select like native text | Translate in place |
|---|---|---|
| ![Captured screen shown as an inset preview](screenshots/capture.png) | ![Two lines selected with handles and a copy toolbar](screenshots/select.png) | ![The same screen translated from German to English](screenshots/translate.png) |

## Install

Get it on
[Google Play](https://play.google.com/store/apps/details?id=com.arslan.textgrab)
or download the latest APK from
[Releases](https://github.com/AhmetCanArslan/TextGrab/releases). Requires
Android 8.0. Before Android 11, screen capture asks for the system's capture
permission on first use and shows a notification while it is on.

## Setup

Only screen capture needs setup; the home screen lists what is still missing.

1. **Turn on screen capture:** enable *TextGrab screen capture* under
   accessibility settings. The service only takes screenshots.
2. **Add the tile:** drag **OCR screenshot** into your quick settings.
3. **Set as assistant app** (optional): pick TextGrab as the digital assistant
   app to capture with a long-press on home. Turn off Circle to Search first.

## Use

- **Screen:** tap the **OCR screenshot** tile or long-press home.
- **Image:** share an image to **TextGrab**, or tap **Choose image**.
- **Camera:** tap **Camera** on the home screen, or long-press the app icon
  and pick **Camera**. Pinch to zoom, tap to focus. Photos are not kept.

Then tap a word, or long-press and drag, to copy, share or search the
selection. The translate button replaces every line in place; tap again for
the original, long-press to pick the target language.

QR codes in the image are outlined next to the text: tap one to read, copy,
share or open what it holds.

## Translation engines

Chosen under **Translation engine** on the home screen. Cloud engines need
your own API key.

| Engine | Notes |
|---|---|
| On-device (ML Kit) | The default. Free, private, offline; about 30 MB per language pack. |
| DeepL | Natural wording, strong on European languages. |
| Google Cloud Translation | The widest language coverage. |
| LLM (OpenAI-compatible) | Any `/chat/completions` endpoint: OpenAI, Gemini, DeepSeek, OpenRouter, Groq, Mistral, Together, Ollama, LM Studio. |
| Claude (Anthropic) | Good with interface wording and short labels. |

## Privacy

- Text recognition always runs on the device.
- The on-device engine uses the internet only to download language packs.
- A cloud engine receives the text of the screen you translate, and only when
  you tap translate.
- A circled region goes to the Google app only to the search app you pick
  (Google Lens, Bing,
  a shopping app or any other app that searches by image), and circled text to your search app only when you tap *Search text*.
- Captures and photos are never saved unless you save a region. The only runtime permission is the
  camera, requested when you first open it.

## Languages

**Recognition:** Latin-script languages, Chinese, Japanese, Korean, Arabic and
Cyrillic. Devanagari is not recognized yet.

**Translation:** about 60 languages on device; cloud engines cover whatever
the service supports.

## adb

```sh
# Capture the screen
adb shell am broadcast --receiver-foreground -a com.arslan.textgrab.action.CAPTURE -p com.arslan.textgrab
# Open the camera
adb shell am start -n com.arslan.textgrab/.CameraActivity
```

## Credits and license

A fork of [notune/TextGrab](https://github.com/notune/TextGrab) that adds
instant screen capture, the assistant gesture, the camera, in-place
translation, CJK recognition and a redesigned interface. Its own package
name, `com.arslan.textgrab`, lets it install next to the original.

The source code is under the [MIT License](LICENSE). The bundled ML Kit SDKs
and models are proprietary Google software, used under the
[ML Kit Terms of Service](https://developers.google.com/ml-kit/terms).
Arabic and Cyrillic recognition uses
[PaddleOCR](https://github.com/PaddlePaddle/PaddleOCR) models (Apache License
2.0) on [ONNX Runtime](https://github.com/microsoft/onnxruntime) (MIT License).
