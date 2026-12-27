<p align="center">
  <img src="app/src/main/res/drawable-xxxhdpi/ic_splash_logo.png" width="120" alt="Sounder logo">
</p>
<h1 align="center">Sounder</h1>
<p align="center"><strong>It's Your Music.</strong></p>
<p align="center">A modern open-source music player for Android — your local library and online streaming in one place.</p>

<p align="center">
  <a href="https://github.com/Sounder-Music-Player/Sounder/releases/latest">
    <img alt="Latest Release" src="https://img.shields.io/github/v/release/Sounder-Music-Player/Sounder?style=flat-square&color=7C3AED&label=release">
  </a>
  <a href="https://www.gnu.org/licenses/gpl-3.0">
    <img alt="License: GPL v3" src="https://img.shields.io/badge/license-GPLv3-E11D48?style=flat-square">
  </a>
  <img alt="Android API 24+" src="https://img.shields.io/badge/Android-API%2024%2B-EA580C?style=flat-square">
  <img alt="61 Languages" src="https://img.shields.io/badge/languages-61-0D9488?style=flat-square">
</p>

<p align="center">
  <a href="https://github.com/Sounder-Music-Player/Sounder/releases/latest"><strong>Download Latest APK</strong></a>
  &nbsp;&bull;&nbsp;
  <a href="https://github.com/Sounder-Music-Player/Sounder/discussions">Discussions</a>
  &nbsp;&bull;&nbsp;
  <a href="https://github.com/Sounder-Music-Player/.github/blob/main/CONTRIBUTING.md">Contributing</a>
</p>

<p align="center">
  <a href="https://ko-fi.com/nov0caina">
    <img alt="Support on Ko-fi" src="https://img.shields.io/badge/Support_on-Ko--fi-FF5E5B?style=for-the-badge&logo=kofi&logoColor=white">
  </a>
  &nbsp;
  <a href="https://www.paypal.com/paypalme/nov0caina">
    <img alt="Donate with PayPal" src="https://img.shields.io/badge/Donate-PayPal-00457C?style=for-the-badge&logo=paypal&logoColor=white">
  </a>
</p>

---

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="Sounder_Branding/Sounder_UI_Showcase.jpeg">
    <source media="(prefers-color-scheme: light)" srcset="Sounder_Branding/Sounder_UI_Showcase_Day.jpeg">
    <img src="Sounder_Branding/Sounder_UI_Showcase.jpeg" width="900" alt="Sounder UI & System Showcase">
  </picture>
</p>

## About

**Sounder** is a free, open-source music player for Android that unites high-fidelity local library management with effortless online music discovery, streaming, synchronized lyrics, and offline downloads — with zero ads and zero trackers.

Sounder is part of the [Sounder-Music-Player](https://github.com/Sounder-Music-Player) organization and is built with a two-layer adaptive visual identity:
- **Night Mode (Midnight Slate)**: `#0D1117` canvas, `#161C24` elevated surfaces, `#2DD4BF` Electric Mint accents
- **Day Mode (Crisp Slate)**: `#F1F5F9` canvas, `#FFFFFF` elevated surfaces, `#0D9488` Deep Teal accents
- **Signature Emblem Gradient**: `#7C3AED` → `#E11D48` → `#EA580C` paired with bundled `Inter` typography

## Features

- **Local & Online in One Place**: Play your device's music library and stream new tracks seamlessly.
- **Ambient Artwork Glow**: Dynamic radial halos derived from album art, artist portraits, and brand emblems.
- **Frosted Glass Shell**: Continuous hardware backdrop blur on the mini-player and bottom navigation bar.
- **Night & Day Adaptive Themes**: Crisp, high-contrast Midnight Slate and Crisp Slate surfaces plus monochrome system media controls.
- **Synchronized Lyrics**: Real-time karaoke-style scrolling with manual sync offsets.
- **Offline Audio Downloads**: Background downloading powered by Android WorkManager.
- **Playback Engine**: Built on a patched [Media3 ExoPlayer](https://developer.android.com/guide/topics/media/exoplayer) with native NDK audio parsing, gapless playback, ReplayGain, and speed/pitch control.
- **Advanced Metadata**: Unified album artist resolution, disc numbers, precise dates, and fast fuzzy search.
- **Android Auto & Widgets**: Adaptive home screen widgets and full automotive playback controls.
- **61 Languages**: Localized user interface across 61 language bundles.
- **100% Free & Open Source**: Licensed under GPLv3 with no ads, no paywalls, and no proprietary trackers.

## Support Sounder

Sounder is developed independently and remains free for everyone. If it improves your daily listening, you can support ongoing development here:

- **Ko-fi**: [ko-fi.com/nov0caina](https://ko-fi.com/nov0caina)
- **PayPal**: [paypal.me/nov0caina](https://www.paypal.com/paypalme/nov0caina)

## Permissions

- `READ_MEDIA_AUDIO` / `READ_EXTERNAL_STORAGE`: Index and play audio files stored on your device.
- `MANAGE_EXTERNAL_STORAGE` *(Optional)*: Manage and delete local audio files directly inside Sounder.
- `INTERNET` & `ACCESS_NETWORK_STATE`: Online discovery, audio streaming, lyrics, and offline downloads.
- `FOREGROUND_SERVICE` & `FOREGROUND_SERVICE_MEDIA_PLAYBACK`: Uninterrupted background playback.
- `POST_NOTIFICATIONS`: Media playback controls and download progress notifications.

## Building

Sounder uses Git submodules and native NDK components for media playback.

```bash
# Clone repository with submodules
git clone --recurse-submodules https://github.com/Sounder-Music-Player/Sounder.git
cd Sounder

# Build debug APK
./gradlew assembleDebug
```

Requirements:
- Android SDK with NDK `28.2.13676358`
- JDK 21 (`jdk21-openjdk`)
- `cmake` and `ninja-build`

## Community & Security

- **Questions & Ideas**: [GitHub Discussions](https://github.com/Sounder-Music-Player/Sounder/discussions)
- **Contributing**: [Contribution Guidelines](https://github.com/Sounder-Music-Player/.github/blob/main/CONTRIBUTING.md)
- **Code of Conduct**: [Contributor Covenant v2.1](https://github.com/Sounder-Music-Player/.github/blob/main/CODE_OF_CONDUCT.md)
- **Security**: Report vulnerabilities privately via [GitHub Security Advisories](https://github.com/Sounder-Music-Player/Sounder/security/advisories/new) or email `soundermusicplayer@gmail.com`.

## License & Attribution

[![GNU GPLv3](https://www.gnu.org/graphics/gplv3-127x51.png)](https://www.gnu.org/licenses/gpl-3.0.en.html)

Sounder is Free Software licensed under the **GNU General Public License v3.0**.

Sounder is a derivative work originally forked from [Auxio](https://github.com/OxygenCobalt/Auxio) (v4.1.5), Copyright &copy; 2021-2024 Alexander Capehart (OxygenCobalt) and contributors.  
Sounder modifications and enhancements are Copyright &copy; 2026 Sounder Project (nov0caina).
