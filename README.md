# Vocal Isolate

Vocal Isolate is an Android app that extracts vocals from a local audio file or a YouTube video. It uses the bundled UVR-MDX-NET-Voc_FT model with ONNX Runtime to separate vocals on the phone. Importing from YouTube uses yt-dlp and requires an internet connection.

## Practical uses

- **Play guitar along with the singer.** Play the isolated vocal through a speaker and accompany it with your own chords, strumming pattern, or fingerpicking arrangement.
- **Practice singing and harmonies.** Listen closely to the singer's phrasing, entrances, and timing, then rehearse your part alongside the vocal.
- **Make your own arrangement.** Bring the vocal into recording software and build an accompaniment with your own guitar, bass, keys, or drums.

## Benefits

- **Practice offline with local files.** Separate vocals from a song already on your phone without an internet connection.
- **Keep the song's timing.** The vocal track follows the original timeline, so you can line up new parts with the singer's entrances and pauses.
- **Export uncompressed audio.** The output is a 44.1 kHz stereo PCM WAV you can use in an audio editor or recording project.

## Use the app

1. Tap **Choose audio file** or **Use YouTube link**.
2. Tap **Isolate vocals**.
3. Preview the result with **Play** or export it as a stereo WAV with **Save WAV**.

The app requires Android 8.0 or newer. Vocal isolation quality varies with the recording.

## Build from source

Install JDK 17 and Android SDK Platform 36. Set `ANDROID_HOME` to your Android SDK directory, then run this command from the repository root.

```sh
./gradlew :app:assembleDebug
```

The installable debug APK will be at `app/build/outputs/apk/debug/app-debug.apk`.

## License

Copyright © 2026 Tofaal9152. The original app source is licensed under [GNU GPL v3.0 only](LICENSE).

The model and dependencies are distributed under their respective licenses. [Model credits and license](app/src/main/assets/third-party-notices.txt) · [YouTube downloader licenses and source links](app/src/main/assets/youtube-download-notices.txt) · [ONNX Runtime license](app/src/main/assets/onnxruntime-license.txt) · [ONNX Runtime third-party notices](app/src/main/assets/onnxruntime-notices.txt)
