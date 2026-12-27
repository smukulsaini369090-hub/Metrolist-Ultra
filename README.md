<div align="center">
  <img src="fastlane/metadata/android/en-US/images/icon.png" alt="Metrolist Ultra app icon" width="140" height="140" />
  <h1>Metrolist Ultra (v3.2)</h1>
  <p><strong>A smarter, clearer-sounding version of <a href="https://github.com/MetrolistGroup/Metrolist">Metrolist</a> for Android — made by Mukul Saini.</strong></p>
  <p>
    <a href="https://github.com/smukulsaini369090-hub/Metrolist-Ultra/releases/tag/v3.2-ultra"><img src="https://img.shields.io/badge/Release-v3.2--ultra-2ea043?style=for-the-badge" alt="Metrolist Ultra v3.2-ultra" /></a>
    <a href="https://github.com/smukulsaini369090-hub/Metrolist-Ultra/blob/main/LICENSE"><img src="https://img.shields.io/badge/License-GPL--3.0-blue?style=for-the-badge" alt="GPL-3.0 License" /></a>
    <img src="https://img.shields.io/badge/Install-Side--by--Side%20Safe-555?style=for-the-badge" alt="Side-by-Side Install" />
  </p>
</div>

## Simple Guide: Before vs. After

Metrolist was already a great ad-free music app with a clean design. **Metrolist Ultra** keeps everything you love about it — and upgrades how your music **actually sounds** on every phone speaker, car stereo, soundbar, headphone, and USB audio adapter, automatically, without making you fiddle with confusing settings.

| What You Notice | Before (Original Metrolist) | After (Metrolist Ultra v3.2) |
| :--- | :--- | :--- |
| **Setup** | You had to tweak sound settings yourself for different speakers or cars. | **Works on its own.** One tap turns on smart sound tuning for every song and device. |
| **Car & Soundbar Sound** | Bass could sound boomy or muddy, and vocals could get buried behind music. | **Clear voices & tight bass.** Car stereos, Android Auto, and soundbars automatically get crisp, punchy sound with zero mud. |
| **One-Tap Vocal Clarity** | No quick clarity button on the player screen. | **One `Crystal` button** right on the Now Playing screen makes singers and lyrics pop instantly on any speaker or earbud. |
| **Concert Hall Mode** | Not included. | **Built-in Concert Hall** adds spacious auditorium depth while keeping bass tight and lyrics sharp. Automatically turns off on TVs/soundbars so sound never echoes twice. |
| **Quiet vs. Loud Songs** | Old or quiet songs sounded too soft, while loud songs could sound harsh at high volume. | **Balanced automatically.** Smoothly lifts quiet songs and calms harsh/loud parts with zero sudden volume jumps. |
| **Phone Speaker Protection** | Cranking volume to 90–100% could make small phone speakers crackle. | **Clean at high volume.** Automatically protects small phone speakers from distortion and rattling. |
| **Headphones & Earbuds** | Standard left/right headphone sound can feel tiring during long listening. | **Relaxed, natural headphone feel.** Gently eases ear fatigue on verified headphones/TWS — and turns off automatically for speakers and cars. |
| **Unplugging a USB Adapter** | Music could suddenly blast out of the phone speaker on some phones. | **Instant auto-pause** the moment you unplug a USB audio adapter / DAC. |
| **Remembers Each Device** | Same flat settings every time you reconnected your car or earbuds. | **Remembers your favorite setting** separately for up to 32 devices (car, earbuds, speaker, soundbar). |
| **Extra Permissions** | — | **Zero new permissions.** Never asks for extra Bluetooth access popups. |
| **Installing Alongside Original** | Only one Metrolist app could be installed. | **Installs side-by-side** (`com.custom.metrolist.ultra`) so you can keep official Metrolist too. |
| **App Credits** | Original Metrolist team credited. | **Mukul Saini** credited under *Metrolist Ultra* in **Settings → About**, with 100% of original Metrolist creator/team credits and GPL-3.0 license preserved. |

### What Stayed the Same?
- 100% free, open-source (GPL-3.0), no ads, no tracking, no paid keys, and no forced login.
- All original Metrolist features (clean Material Design look, lyrics, recognition, casting, playlists, downloads) still work as before.
- You can still manually fine-tune the 10-band equalizer anytime you want.

### Credits
- **Metrolist Ultra:** [Mukul Saini](https://github.com/smukulsaini369090-hub)
- **Original Metrolist Base App:** [Mo Agamy](https://github.com/mostafaalagamy) and the [MetrolistGroup/Metrolist](https://github.com/MetrolistGroup/Metrolist) contributors (`v14.2.1`, GNU GPLv3)

> **Sideload signing note:** The downloadable `v3.2-ultra` universal APK is signed with a local debug key for easy sideloading (works on `arm64-v8a`, `armeabi-v7a`, `x86`, and `x86_64`).

<details>
<summary><strong>For Developers: Build Commands & Verified Technical Checks</strong></summary>

- **Audio & DSP pipeline:** End-to-end 32-bit float (`C.ENCODING_PCM_FLOAT`) with 16-bit fallback across `EqualizerAudioProcessor`, `NormalizationAudioProcessor`, `ConcertHallAudioProcessor` (8ch/4ch unitary Hadamard FDN + LR4 dry-bass lock), `CrystalClarityAudioProcessor` (M/S vocal focus, `6.8 kHz` de-esser, `1.5s` RMS adaptation, `70 Hz` speaker excursion guard), and headphone-only Mid/Side `Bs2bCrossfeedAudioProcessor`.
- **Route & stream safety:** `DeviceSubTypeClassifier`, LRU-32 `deviceAudioMemoryJson`, `AudioOffloadEligibility` gating, `StudioDspManager` OEM guards (`-0.1 dBFS` limiter coordination + API 34+ USB bit-perfect gate), immediate USB DAC detach pause, `AudioStreamQualitySelector` (`774`/`141` → `251` → `140`), and optional `LOSSLESS_REGISTRY_URL` (`""` by default, zero bundled mirrors).
- **Verified checks:** `50/50` targeted audio unit tests passed, `lintVitalFossRelease` reported `No issues found.`, R8 `0` missing-class warnings, `15.73 MB` universal 4-ABI release APK (`SHA-256: e47d1dec5818ad62644cb563179442f232fdec133dd5e1b731ea6a9f8bb473b5`), and live Pixel 10a `audio_flinger` A→B→A check (`AUDIO_FORMAT_PCM_FLOAT 0x5`, `Flags: 0x000`, `0` underruns, `FATAL=0`, `R8=0`, `LEAK=0`).

```powershell
# Optional in local.properties:
# LOSSLESS_REGISTRY_URL=https://your-registry.example/mirrors.json

.\gradlew.bat :androidApp:testFossDebugUnitTest :androidApp:assembleFossRelease --build-cache --parallel
adb install -r androidApp\build\outputs\apk\foss\release\androidApp-foss-release.apk
```

</details>

---

## Upstream Metrolist README

<div style="display: flex; gap: 1rem;">
  <img src="fastlane/metadata/android/en-US/images/icon.png" alt="Metrolist app icon" width="200" height="200" />
  <div>
      <h1>Metrolist</h1>
      <h3>A Material Design YouTube Music client for Android, iOS and desktop</h3>
      <div style="display: flex; gap: 1rem;">
        <a href="https://github.com/MetrolistGroup/Metrolist/releases"><img src="https://img.shields.io/github/v/release/MetrolistGroup/Metrolist?style=for-the-badge&labelColor=0d1117" alt="Latest release" /></a>
        <a href="https://github.com/MetrolistGroup/Metrolist/blob/main/LICENSE"><img src="https://img.shields.io/github/license/MetrolistGroup/metrolist?style=for-the-badge&labelColor=0d1117" alt="License" /></a>
        <a href="https://github.com/MetrolistGroup/Metrolist/releases"><img src="https://img.shields.io/github/downloads/MetrolistGroup/Metrolist/total?style=for-the-badge&labelColor=0d1117" alt="Downloads" /></a>
      </div>
  </div>
</div>

<br>

<div style="display: flex; gap: 0.5rem; align-items: center;">
  <a href="https://www.blacksmith.sh"><img src="assets/blacksmith-powered.svg" alt="CI powered by Blacksmith" height="32" /></a>
  <a href="https://signpath.org"><img src="assets/signpath-powered.svg" alt="Signing powered by SignPath" height="32" /></a>
  <a href="https://sentry.io"><img src="assets/sentry-powered.svg" alt="Monitoring powered by Sentry" height="32" /></a>
  <a href="https://app.greptile.com/signup?ref=MTM4MzkwOjA5NzYwNWQ3LTcxMjEtNDFhZS04MzRkLTExOTNiNGYzYWRkYQ=="><img src="assets/greptile-powered.svg" alt="Reviews powered by Greptile" height="32" /></a>
  <br>
  <a href="https://dsc.gg/metrolist"><img src="https://img.shields.io/badge/Discord-5865F2?style=for-the-badge&logo=discord&logoColor=white" alt="Discord" height="32" /></a>
  <a href="https://t.me/metrolistapp"><img src="https://img.shields.io/badge/Telegram-2CA5E0?style=for-the-badge&logo=telegram&logoColor=white" alt="Telegram" height="32" /></a>
</div>

<br>

> [!WARNING]
> <details>
>   <summary>The use of Metrolist to access YouTube Music may violate YouTube's Terms of Service.</summary>
>   <p>You use Metrolist at your own risk. You are solely responsible for any consequences. Metrolist's contributors are not liable for damages, claims or actions against your account. We have received no reports of bans or restrictions for using Metrolist, but that does not guarantee your account's safety.</p>
> </details>
>
> YouTube Music is region-restricted. If the service is unavailable in your region, you need a [VPN or proxy in a supported region](https://one.one.one.one/) to use the app. [Changing your DNS](https://developers.cloudflare.com/1.1.1.1/setup/) can bypass some blocks.

<div align="center">

<h1><a id="screenshots"></a>Android screenshots</h1>

<img src="fastlane/metadata/android/en-US/images/phoneScreenshots/android-1.png" alt="Android - Home screen" width="30%" />
<img src="fastlane/metadata/android/en-US/images/phoneScreenshots/android-2.png" alt="Android - Library screen" width="30%" />
<img src="fastlane/metadata/android/en-US/images/phoneScreenshots/android-3.png" alt="Android - Recognize music screen" width="30%" />
<img src="fastlane/metadata/android/en-US/images/phoneScreenshots/android-4.png" alt="Android - Listen together screen" width="30%" />
<img src="fastlane/metadata/android/en-US/images/phoneScreenshots/android-5.png" alt="Android - Player screen" width="30%" />
<img src="fastlane/metadata/android/en-US/images/phoneScreenshots/android-6.png" alt="Android - Lyrics screen" width="30%" />

</div>

<div align="center">

<h1><a id="screenshots"></a>Desktop screenshots</h1>

<img src="fastlane/metadata/android/en-US/images/Screenshots/desktop-1.png" alt="Home screen" width="30%" />
<img src="fastlane/metadata/android/en-US/images/Screenshots/desktop-2.png" alt="Library screen" width="30%" />
<img src="fastlane/metadata/android/en-US/images/Screenshots/desktop-3.png" alt="Player screen" width="30%" />

</div>

<div align="center">

<h1><a id="screenshots"></a>iOS screenshots</h1>

<img src="fastlane/metadata/android/en-US/images/phoneScreenshots/ios/ios-1.png" alt="iOS - Home screen" width="30%" />
<img src="fastlane/metadata/android/en-US/images/phoneScreenshots/ios/ios-2.png" alt="iOS - Library screen" width="30%" />
<img src="fastlane/metadata/android/en-US/images/phoneScreenshots/ios/ios-3.png" alt="iOS - Listen together screen" width="30%" />
<img src="fastlane/metadata/android/en-US/images/phoneScreenshots/ios/ios-4.png" alt="iOS - Player screen" width="30%" />
<img src="fastlane/metadata/android/en-US/images/phoneScreenshots/ios/ios-5.png" alt="iOS - Artist screen" width="30%" />
<img src="fastlane/metadata/android/en-US/images/phoneScreenshots/ios/ios-6.png" alt="iOS - Account menu" width="30%" />

</div>

<div align="center">
<h1>Features</h1>
</div>

- YouTube Music playback with or without signing in
- Android 7+, iOS 15+, Windows 10+, macOS 15+ and Linux support
- Material 3 Expressive design
- Discord Rich Presence and scrobbling through Last.fm and ListenBrainz
- No ads
- Listen Together for shared playback online
- Casting to Google Cast, F-Cast, SONOS and Sendspin devices and Music Assistant, and over DLNA (Android and desktop)
- Backup and playlist imports from 30+ clients and 6 services
- Spotify and Apple Music links that open the same music from search
- Music recognition through Shazam
- Lyrics with translation and romanization
- Translations in over 15 languages
- Video playback (Android and desktop)
- Content filters for AI-generated content, explicit-only playback and SFW-only playback
- Canvas from Apple Music, Spotify and YouTube Music
- Player, thumbnail, miniplayer and background styles
- Custom fonts and app icons

> [!TIP]
> <p>See the <a href="https://metrolist.cc/#faq">FAQ</a> for common questions.</p>

<br>

<div align="center">

<h1><a id="download-now"></a>Download now</h1>

<p>Setup guides: <a href="docs/install/android.md">Android</a> · <a href="docs/install/ios.md">iOS</a> · <a href="docs/install/windows.md">Windows</a> · <a href="docs/install/macos.md">macOS</a> · <a href="docs/install/linux.md">Linux</a></p>

<h3>Android</h3>
<p><sub>Android 7+ · standard builds update in the app · <a href="docs/install/android.md#update-and-uninstall">FOSS updates</a></sub></p>
<p>
  <a href="https://github.com/MetrolistGroup/Metrolist/releases/latest/download/Metrolist.apk"><img alt="Download the stable Android APK" src="assets/badges/platform/android-stable.svg"></a>
  <a href="https://github.com/MetrolistGroup/Metrolist/releases/download/nightly/Metrolist.apk"><img alt="Download the nightly Android APK" src="assets/badges/platform/android-nightly.svg"></a>
</p>
<p>
  <a href="https://apps.obtainium.imranr.dev/redirect?r=obtainium://add/https://github.com/MetrolistGroup/Metrolist/"><img alt="Add Metrolist to Obtainium" src="assets/badges/platform/store-obtainium.svg"></a>
  <a href="https://apt.izzysoft.de/fdroid/index/apk/com.metrolist.music"><img alt="Get Metrolist from IzzyOnDroid" src="assets/badges/platform/store-izzyondroid.svg"></a>
  <a href="https://www.openapk.net/metrolist/com.metrolist.music/"><img alt="Get Metrolist on OpenAPK" src="assets/badges/platform/store-openapk.svg"></a>
</p>

<h3>iOS</h3>
<p><sub>iPhone and iPad · iOS 15+ · sideload with AltStore, SideStore, TrollStore or Sideloadly</sub></p>
<p>
  <a href="https://github.com/MetrolistGroup/Metrolist/releases/latest/download/Metrolist.ipa"><img alt="Download the iOS IPA" src="assets/badges/platform/ios-ipa.svg"></a>
</p>
<p><sub>For updates, add the <a href="https://github.com/MetrolistGroup/Metrolist/releases/latest/download/metrolist-altstore.json">AltStore and SideStore source</a></sub></p>

<h3>Windows</h3>
<p><sub>Windows 10+</sub></p>
<p>
  <a href="https://github.com/MetrolistGroup/Metrolist/releases/latest"><img alt="Download the Windows x64 installer" src="assets/badges/platform/windows-installer.svg"></a>
  <a href="https://github.com/MetrolistGroup/Metrolist/releases/latest/download/Metrolist-Desktop-windows.zip"><img alt="Download the portable Windows x64 ZIP" src="assets/badges/platform/windows-portable.svg"></a>
  <a href="https://github.com/MetrolistGroup/Metrolist/releases/latest"><img alt="Download the portable Windows ARM64 ZIP" src="assets/badges/platform/windows-arm64.svg"></a>
</p>
<p><b>Scoop</b></p>

```powershell
scoop bucket add metrolist https://github.com/MetrolistGroup/scoop-bucket
scoop install metrolist/metrolist
```

<h3>macOS</h3>
<p><sub>macOS 15+ · unsigned, so you need to trust it on first launch</sub></p>
<p>
  <a href="https://github.com/MetrolistGroup/Metrolist/releases/latest"><img alt="Download the macOS DMG for Apple silicon" src="assets/badges/platform/macos-apple-silicon.svg"></a>
  <a href="https://github.com/MetrolistGroup/Metrolist/releases/latest"><img alt="Download the macOS DMG for Intel" src="assets/badges/platform/macos-intel.svg"></a>
</p>
<p><b>Homebrew</b></p>

```sh
brew trust metrolistgroup/tap
brew install --cask metrolistgroup/tap/metrolist
brew install metrolistgroup/tap/metrolist
```

<h3>Linux</h3>
<p><sub>glibc · x86_64 and ARM64</sub></p>
<p>
  <a href="https://github.com/MetrolistGroup/Metrolist/releases/latest"><img alt="Download the Linux AppImage" src="assets/badges/platform/linux-appimage.svg"></a>
</p>
<p><b>Flatpak</b> <sub>from <a href="https://flatpark.org/apps/com.metrolist.desktop/">flatpark</a></sub></p>

```sh
flatpak install https://dl.flatpark.org/com.metrolist.desktop.flatpakref
```

<p><b>Arch Linux</b> <sub>community <a href="https://aur.archlinux.org/packages/metrolist-desktop-bin">AUR package</a>, x86_64 only</sub></p>

```sh
yay -S metrolist-desktop-bin
```

<p><b>Nix</b></p>

```sh
nix profile install github:MetrolistGroup/Metrolist
```

<p><b>Homebrew</b></p>

```sh
brew trust metrolistgroup/tap
brew install --cask metrolistgroup/tap/metrolist
brew install metrolistgroup/tap/metrolist
```

</div>

<br>

<div align="center">

<h1><a id="support-the-project"></a>Support the project</h1>

Metrolist is free and open-source. Donations support its development.

<p>
  <a href="https://github.com/sponsors/nyxiereal"><img src="https://img.shields.io/badge/Sponsor-nyxiereal-ea4aaa?style=for-the-badge&logo=githubsponsors&logoColor=white" alt="Sponsor nyxiereal" /></a>
  <a href="https://www.buymeacoffee.com/mostafaalagamy"><img src="https://img.shields.io/badge/Buy%20Me%20a%20Coffee-mostafaalagamy-FFDD00?style=for-the-badge&logo=buymeacoffee&logoColor=black" alt="Buy Me a Coffee" /></a>
  <a href="https://github.com/sponsors/l6t9"><img src="https://img.shields.io/badge/Sponsor-l6t9-ea4aaa?style=for-the-badge&logo=githubsponsors&logoColor=white" alt="Sponsor l6t9" /></a>
  <a href="https://github.com/sponsors/adrielggmotion"><img src="https://img.shields.io/badge/Sponsor-adrielggmotion-ea4aaa?style=for-the-badge&logo=githubsponsors&logoColor=white" alt="Sponsor adrielggmotion" /></a>
</p>

<details>
  <summary>Donate Monero to Mo Agamy</summary>
  <p>
    <img src="assets/XMR.png" alt="Monero QR code" width="150" />
  </p>

44XjSELSWcgJTZiCKzjpCQWyXhokrH9RqH3rpp35FkSKi57T25hniHWHQNhLeXyFn3DDYqufmfRB1iEtENerZpJc7xJCcqt

</details>
</div>

<br>

<div align="center">

<h1>Special thanks</h1>

Metrolist uses these projects and services.

<table>
  <thead>
    <tr>
      <th align="center">Project</th>
      <th align="center">Contribution</th>
    </tr>
  </thead>
  <tbody>
    <tr>
      <td align="center"><a href="https://github.com/aleksey-saenko/MusicRecognizer">MusicRecognizer</a></td>
      <td>Music recognition through the Shazam API</td>
    </tr>
    <tr>
      <td align="center"><a href="https://github.com/MetrolistGroup/innertubex">InnerTubeX</a></td>
      <td>YouTube streaming engine</td>
    </tr>
    <tr>
      <td align="center">Lyprio</td>
      <td>Lyrics provider</td>
    </tr>
    <tr>
      <td align="center"><a href="https://github.com/MetrolistGroup/metroserver">metroserver</a></td>
      <td>Listen Together real-time synchronization backend</td>
    </tr>
    <tr>
      <td align="center"><a href="https://www.blacksmith.sh">Blacksmith</a></td>
      <td>GitHub Actions runners for CI</td>
    </tr>
    <tr>
      <td align="center"><a href="https://app.greptile.com/signup?ref=MTM4MzkwOjA5NzYwNWQ3LTcxMjEtNDFhZS04MzRkLTExOTNiNGYzYWRkYQ==">Greptile</a></td>
      <td>AI code review on pull requests</td>
    </tr>
  </tbody>
</table>
</div>

<br>

<div align="center">

<h1><a id="translations"></a>Translations</h1>

[![Crowdin](https://badges.crowdin.net/metrolist/localized.svg)](https://crowdin.com/project/metrolist)

<p>We use Crowdin to translate Metrolist. <a href="https://crowdin.com/project/metrolist">Contribute a translation</a>.</p>
</div>

<br>

<div align="center">
<h1>Contributors</h1>
<p>To contribute code, start with the <a href="docs/README.md">developer docs</a>.</p>
<a href="https://github.com/MetrolistGroup/Metrolist/graphs/contributors">
  <img src="https://contrib.rocks/image?repo=MetrolistGroup/Metrolist" alt="Contributors" />
</a>
</div>

<br>

> [!WARNING]
> <h2>Legal disclaimer</h2>
> <p>This project is not affiliated with, funded, authorized or endorsed by YouTube, Google LLC, MetroList MLS, or their affiliates and subsidiaries.</p>
>
> <p>All trademarks, service marks, and intellectual property rights referenced in this project belong to their respective owners.</p>

<br/>

<div align="center">

**Developed by [the Metrolist development team](https://github.com/MetrolistGroup)**

**This project stands with Palestine 🇵🇸**

</div>
