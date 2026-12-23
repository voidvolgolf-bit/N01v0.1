# MangaTranslate

Android 8+ manga/manhwa reader. Kotlin + Jetpack Compose.

## Features
- MangaDex catalogue search, chapter listing and online page reader.
- AniList anime search.
- On-device OCR using ML Kit (Latin, Japanese, Chinese and Korean recognizers).
- On-device translation using ML Kit Translate; language models are downloaded on demand.
- Translation overlay: masks detected text rectangles and draws translated text over the page.
- Russian/English target-language switch.
- Bookmarks, reading position, chapter downloads for offline reading.
- Configurable auto-scroll, light/dark theme, no ads or paid features.

## Build
Open in Android Studio (AGP 8.9.2 / Gradle 8.11.1 / JDK 17) or run:
`gradle assembleDebug` (Gradle 8.11.1, JDK 17)

Android minSdk 26, targetSdk 35.

## Notes
OCR/translation quality depends on image quality and supported scripts. The overlay uses a light bubble mask and is not generative inpainting; complex textured backgrounds may show a patch. ML Kit language models download on first use.
