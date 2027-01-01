# <img src="docs/ytab.svg" width="48" height="48" align="middle" alt=""> YTab

YTab is an independent, YouTube-only fork of [NewPipe](https://github.com/TeamNewPipe/NewPipe) for Android. You can cast straight to your TV, bookmark a video in one tap and play downloads without leaving the app.

**[Download the latest release](https://github.com/immunizedcarbon/YTab/releases/latest)** · Android 15 or later · 64-bit ARM · English, German, French and Spanish

To update, open the APK and choose **Update**. Your library and settings stay on the device. In a GitHub release build, **About YTab → Source code** opens the exact commit used to build that APK.

## What’s different from NewPipe?

[NewPipe](https://newpipe.net/) brings YouTube, PeerTube, SoundCloud and other services together. If you use NewPipe for YouTube, you’ll find the familiar layout, local subscriptions, playlists and background playback here too. Neither app requires you to sign in.

| Task | NewPipe | YTab |
| --- | --- | --- |
| Save a video | Add it to a local playlist. | Tap the bookmark to add it to **Saved videos**, newest first. |
| Play a download | Choose an app to open the file. | Choose **Play** or **Background** right in YTab. |
| Watch on TV | Send a video to Kodi through the Kore app. | Pick a Google Cast, FCast or DLNA receiver directly in the player. |

**Speed and pitch.** Adjust either slider while listening to hear the change straight away. Tap **Apply** to keep both settings or close the dialog to go back to your saved values.

**Shorts.** The Shorts tab uses portrait thumbnails. Vertical videos also open in portrait in full screen, and the pop-up follows the video’s orientation.

**Switching apps.** Head to your home screen and the audio keeps playing. When YouTube provides separate tracks or DASH, YTab can stop loading the picture until you return. Picture-in-picture keeps the video visible. HLS and streams that bundle audio and video may still use video data.

**Headphones.** YTab also checks for a disconnected headset while a track is loading. If a cast connection fails, press **Play** to resume locally.

**Browse while listening.** Start a talk in **Background**, then open another video to read its comments or description. Your audio and queue keep going. Tap **Play** or **Background** on the new page when you want to switch. Starting **Background** on the video page keeps that page open. **Back** takes you to the list.

**Listening on the go.** Choose **Background** to start with just the audio when a separate track is available. By default, YTab only tries to cache the whole track on unmetered connections. You can change this under **Settings → Playback → Preload full audio**. Use **Download** if you need a copy for later.

**Offline playback.** Download an interview, watch the first half on the train, then tap **Background** and listen to the rest on your walk home. YTab uses the same file, so you only download it once.

**Casting.** When you disconnect from the TV, YTab waits for you to tap **Play** before resuming on your phone. Use a trusted network for casting, since the Google Cast library doesn’t verify the receiver’s certificate.

## Finding videos

Type at least two characters and pause. YTab sends your text to Google for YouTube suggestions and then to YouTube for results. Tap a suggestion to search or tap its arrow to keep editing. Turn off **Settings → History → Search as you type** to wait for confirmation before sending a query. **Search history** is a separate setting. Only searches you confirm are saved. Recognized links and restored drafts wait for you to confirm. When you return from full screen or picture-in-picture, the same search keeps its suggestions and scroll position.

Tap **Relevance** to sort the videos you’ve loaded by age or length. **Newest first** estimates age from labels like “2 days ago”. Ties keep their original order and missing values come last. **Load more** adds another page to the same sorted list. **Any length** filters the search on YouTube by video length, including subsequent pages.

## Browsing YouTube

- **Channel shortcuts.** Share a channel or open it in a browser from the channel header. If the YouTube app is available, you can open the channel there too.
- **Going back.** Back returns to the previous video in a queue or to a video you opened earlier. Tap the down arrow to minimize the player straight away. The five main tabs share a single home screen.
- **Subscriptions and live streams.** Refresh **What’s new** for all your subscriptions or just one channel group. Choose a country and language for public streams in the separate **Live** tab. Both lists refresh only when you ask.
- **Tablet layout.** In landscape, keep the video and its details on the left while you browse comments or related videos on the right.
- **Comment sorting.** Switch between **Top comments** and **Newest first** when YouTube offers both options.

## Try YTab alongside NewPipe

Both apps can stay installed. You can copy your YouTube library over in two steps.

1. In NewPipe, go to **Settings → Backup and restore → Export database**.
2. In YTab, go to **Settings → Local backup → Import backup** and select the ZIP.

YTab imports subscriptions, channel groups, playlists, history and playback positions from NewPipe backups that use [database schema 9](core-model/src/main/assets/newpipe-v9.sql). The ZIP contains personal data, so keep it private. Downloaded media stays separate.

## Inside YTab

YTab’s own Android code and unit tests are **100% Kotlin** across all five modules. The app targets Android 17 (`targetSdk 37`) and supports Android 15 and later (`minSdk 35`).

Jetpack Compose handles the phone and tablet layouts. Media3 powers playback and Android’s media controls. When you bookmark a video, Room and Kotlin Flow update **Saved videos** without a manual refresh.

## Building from source

The [version catalog](gradle/libs.versions.toml) includes preview and snapshot builds. The build checks selected snapshots against [recorded checksums](gradle/runtime-snapshots.sha256), so a changed upstream artifact can stop a fresh build.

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
