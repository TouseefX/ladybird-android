# Ladybird for Android

An unofficial Android port of [Ladybird](https://ladybird.org), the truly independent web browser that uses a novel
engine based on web standards.

<p align="center">
  <img src="UI/Android/images/demo.gif" width="190" alt="Ladybird for Android opening ladybird.org from the new tab page, scrolling it, opening a Wikipedia article in a new tab, and showing its tabs">
  <img src="UI/Android/fastlane/metadata/android/en-US/images/phoneScreenshots/1.png" width="190" alt="The new tab page of Ladybird for Android, with its indigo band, a search field and the most visited sites">
  <img src="UI/Android/fastlane/metadata/android/en-US/images/phoneScreenshots/2.png" width="190" alt="A Wikipedia article in Ladybird for Android, in dark mode">
  <img src="UI/Android/fastlane/metadata/android/en-US/images/phoneScreenshots/4.png" width="190" alt="The tab switcher of Ladybird for Android, with six tabs">
</p>

> [!IMPORTANT]
> This port is made outside the Ladybird project, which doesn't support it. Please report problems with it
> [here](https://github.com/kleops9/ladybird-android/issues), not to the Ladybird project. Like Ladybird itself, it's
> alpha software: expect sites that don't work, and crashes.

## About this project

Ladybird for Android is a hobby project, made in spare time by [kleops9](https://github.com/kleops9) together with
[Claude Code](https://claude.com/claude-code), Anthropic's AI coding assistant. There's no guarantee of support, though reports and suggestions are welcome.

## Trying it

Download the APK of the [latest release](https://github.com/kleops9/ladybird-android/releases) on your phone, and open
it to install it. Android asks once to allow installing apps from your browser or file manager. It needs an ARM phone
with Android 11 or later, 64-bit or 32-bit. New releases install over the old one.

To get updates on your phone, use one of these. Both install the same APKs, signed with the same key:
- **F-Droid:** add the repository `https://kleops9.github.io/ladybird-android-fdroid/repo` in the F-Droid app, under
  Settings › Repositories. Its fingerprint is
  `E51AAFCA96A6CCCB85EAE737E1307A01A5ACBDB58A1999BE242C25B7C2042D0F`. This is the project's own repository: the app
  isn't in F-Droid's main one.
- **[Obtainium](https://obtainium.imranr.dev):** add `https://github.com/kleops9/ladybird-android`. Turn on
  "Include prereleases" to test versions before they're released, which F-Droid doesn't offer.

The [changelog](UI/Android/CHANGELOG.md) lists what each release brings and what doesn't work yet.

## How it compares

These numbers are a reference point to measure later releases against, not a verdict. They come from a Samsung Galaxy
A15 (SM-A156B, 90 Hz screen):
- Ladybird: a test build of the next release, with upstream Ladybird as of 2026-12-10, measured on 2026-12-10.
- Chrome 158 and Firefox 161, measured on 2026-12-08.
- No ad blocking, and Cloudflare's 1.1.1.1 for DNS in every browser.
- Every browser started with no tabs open and ran three times. The numbers are the averages.

Browsing the same five pages for about three minutes each time (Wikipedia, BBC News, GitHub, The Verge, CNN):

| | Ladybird | Chrome | Firefox |
|---|---|---|---|
| Memory (PSS of all its processes) | 1199 MB | 1219 MB | 1223 MB |
| CPU time | 272 s | 271 s | 279 s |
| Battery, as Android estimates it | 12.3 mAh | 14.1 mAh | 14.0 mAh |

Frames per second on a test page, out of the screen's 90:

| | Ladybird | Chrome | Firefox |
|---|---|---|---|
| 600 elements moved by JavaScript | 14 | 88 | 24 |
| 1500 circles drawn on a canvas | 12 | 80 | 40 |
| Scrolling a long article | 85 | 90 | 90 |

Ladybird scrolls at nearly the screen's rate and uses the least battery here, with about as much memory and CPU time
as Chrome. Its memory changes with the number of processes it runs, between 29 and 34 here. Animation is still slow.

## What's here

- `android`: the port, on top of the upstream engine. Releases are tagged `v0.x.y`.
- `master`: a mirror of [upstream Ladybird](https://github.com/LadybirdBrowser/ladybird).

The Android app is in [UI/Android](UI/Android), and the few changes to the engine are commits of their own on
`android`. [Documentation/BuildInstructionsAndroid.md](Documentation/BuildInstructionsAndroid.md) explains how to build
it, how it works, and how releases are made. Ladybird and this port are under the 2-clause BSD license, in
[LICENSE](LICENSE).

---

*The rest of this file is upstream Ladybird's README.*

# Ladybird

[Ladybird](https://ladybird.org) is a truly independent web browser, using a novel engine based on web standards.

> [!IMPORTANT]
> Ladybird is alpha software, so some websites won’t work, and it will crash sometimes.
> When that happens, tell us! You can report a broken site from inside the browser.
> After a crash, you can read the crash report and decide whether to send it.
> Our [privacy policy](https://ladybird.org/privacy/) has the details.

## Features

We aim to build a complete, usable browser for the modern web.

Ladybird uses a [multi-process architecture](Documentation/ProcessArchitecture.md) with a main UI process,
WebContent renderer processes, and helper processes for tasks such as networking, image decoding, compositing and media.

Documents from different sites run in separate renderer processes, each sandboxed from the rest of the system. On Android,
each runs in an isolated process of its own, as image decoding does: Android gives it a user ID of its own, with no
permissions and no access to the app's data, and a system-call filter confines it further. The GPU, network and media
processes run as the app itself, inside system-call filters of their own.
Image decoding and network connections are done out of process, separately for each site, to be more robust against
malicious content.

At the moment, many core library support components are inherited from SerenityOS:

- LibWeb: Web rendering engine
- LibJS: JavaScript engine
- LibWasm: WebAssembly implementation
- LibCrypto/LibTLS: Cryptography primitives and Transport Layer Security
- LibHTTP: HTTP/1.1 client
- LibGfx: 2D Graphics Library, Image Decoding and Rendering
- LibUnicode: Unicode and locale support
- LibMedia: Audio and video playback
- LibCore: Event loop, OS abstraction layer
- LibIPC: Inter-process communication

## How do I run this?

Download the alpha release for Linux or macOS from [ladybird.org](https://ladybird.org/download/).

To build it yourself, see the [build instructions](Documentation/BuildInstructionsLadybird.md).

Ladybird runs on Linux, macOS, Windows (with WSL2), and many other \*Nixes.

## How do I read the documentation?

Code-related documentation can be found in the [documentation](Documentation/) folder.

## Get in touch and participate!

Join [our Discord server](https://discord.gg/nvfjVJ4Svh) to participate in issue and development discussions.

Please read [Getting involved with Ladybird](Documentation/GettingStartedContributing.md) if you're new to Ladybird and want to help.

Before opening an issue, please see the [issue policy](CONTRIBUTING.md#issue-policy) and the [detailed issue-reporting guidelines](ISSUES.md).

The project participation guidelines can be found in [`CONTRIBUTING.md`](CONTRIBUTING.md).

## License

Ladybird is licensed under a 2-clause BSD license.
