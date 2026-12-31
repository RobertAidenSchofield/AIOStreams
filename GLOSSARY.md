# AIOStreams Live TV & Android Playback

Domain language for unified live television, on-device IPTV, multi-stream playback, and app release verification in this fork.

## Language

**Live TV Catalog**:
The unified profile-scoped directory of channels, channel groups, guide windows, and programme schedules drawn from remote server sources and **Native IPTV Sources**.
_Avoid_: Live TV service, IPTV bridge, channel store

**Playback Target**:
A resolved playable channel or catch-up programme paired with the source identity required to begin playback directly.
_Avoid_: Stream DTO, playable wrapper

**Native IPTV Source**:
An on-device M3U playlist or Xtream Codes subscription whose credentials, channels, and XMLTV guide are stored encrypted locally on the device and scoped to a single signed-in profile.
_Avoid_: Local server, device profile, IPTV account

**Multiview Session**:
A coordinated multi-stream viewing state holding up to four active channels, the single audible channel, and normalized tile geometry shared between the overlay controls and the video stage.
_Avoid_: Multiview widget, split-screen grid

**Release Verifier**:
The integrity module that selects an eligible application release for the device architecture and verifies its cryptographic digest before installation.
_Avoid_: Update checker, APK downloader

**Scoreboard Feed**:
Live and scheduled sports fixtures matched against the **Live TV Catalog** to surface active broadcasts.
_Avoid_: Sports scraper, ESPN helper
