# YTab

YTab is an independent fork of [NewPipe](https://github.com/TeamNewPipe/NewPipe) for Android. It keeps NewPipe’s familiar layout and focuses on YouTube. Follow channels, watch videos or listen with the screen off. No sign-in is required.

**Android 15 or later** · **64-bit ARM** · English, German, French and Spanish

## Using YTab

- **Catch up on your channels.** Refresh **What’s new** when you want to see new uploads and upcoming streams. You can also refresh a single group of channels. The **Live** tab shows public streams for your chosen region and language.
- **Listen while you browse.** Press and hold a video and choose **Background**. Drag tracks into a different order in the queue without changing the saved playlist.
- **Save for later.** A bookmark adds a video to **Saved videos**. Download the video or just the audio if you want to play it offline.
- **Watch on a larger screen.** On a tablet, keep the video in view alongside comments or related videos. YTab also supports Google Cast, FCast and DLNA. Cast only on a trusted network. The Google Cast library doesn’t verify the receiver’s certificate.

Coming from NewPipe? Import a backup in **Settings** to bring over YouTube subscriptions, channel groups, playlists, history and playback positions. YTab supports NewPipe’s version 9 database format. Downloaded media stays separate.

## Building from source

YTab uses Kotlin, Jetpack Compose and Media3. The [version catalog](gradle/libs.versions.toml) includes preview and snapshot builds. The build checks selected snapshots against [recorded checksums](gradle/runtime-snapshots.sha256), so a changed upstream artifact can stop a fresh build.

On Linux, install JDK 17, Python 3.11 or later, OpenSSL and the Android SDK. Set `ANDROID_HOME` to the SDK directory.

```sh
sdkmanager "platforms;android-37" "platforms;android-37.2" "build-tools;38.0.0-rc2"
```

Set the Gradle property `ytabWebClientKey` in your user-level `~/.gradle/gradle.properties` to the public web client identifier documented in [BgUtils](https://github.com/LuanRT/BgUtils/blob/f842f8a14435a35800ff469d315bb1a7e6d7a64a/src/utils/constants.ts#L3). The value is compiled into the app. Never use a personal API key.

```sh
tools/release
```

This runs the tests and Android lint, then builds and verifies `release/YTab-arm64.apk`. The first run creates a local signing key in `signing/private/ytab/`. Keep that directory private and back it up if you plan to install updates.

## License

YTab is licensed under the [GNU GPL v3](LICENSE). [NewPipe and Castwire](docs/licenses/NewPipe-NOTICE.txt) retain their respective licenses. See the [third-party notices](docs/licenses) and the bundled [EJS](engine-youtube/src/main/assets/ejs) and [LuanRT](engine-youtube/src/main/assets/LuanRT-LICENSE.txt) licenses.
