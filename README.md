# SpeakersInHeads

**1.0.1 · Minecraft 26.3 · Java 25 · Fabric client + Paper server plugin**

Turn player heads into spatial speakers. SIH Core provides native multiplayer through the Minecraft server: automatic connection, shared speaker state, physical groups, stereo pairs, server timeline, and verified MP3 transfer. No rooms, invitations or external cloud services are required. The owner hears a local MP3 while it uploads; listeners receive a verified file and join at the current position. Local Mode remains available.

## Download and install

| Install on | Download | Destination |
| --- | --- | --- |
| **CLIENT MOD — Fabric** | [speakersinheads-1.0.1-fabric-client.jar](https://github.com/klxshdev/SpeakersInHeads/releases/download/v1.0.1/speakersinheads-1.0.1-fabric-client.jar) | Client's `mods` folder |
| **SERVER PLUGIN — Paper** | [sih-core-1.0.1-paper-plugin.jar](https://github.com/klxshdev/SpeakersInHeads/releases/download/v1.0.1/sih-core-1.0.1-paper-plugin.jar) | Server's `plugins` folder |

Minecraft Java 26.3 and Java 25 are required on both sides. The client needs Fabric Loader and Fabric API for 26.3 (validated with Loader 0.20.1 and Fabric API 0.166.2+26.3); SIH Core requires Paper 26.3 (built with Paper API 26.3.build.272-stable). Install one version of each JAR. Keep `plugins/SIHCore` when updating: it contains verified tracks and saved speakers. Sharing MP3 requires consent in Settings → Multiplayer. Each player still needs the client mod.

Use [the 1.0.1 release](https://github.com/klxshdev/SpeakersInHeads/releases/tag/v1.0.1) for checksums, source archives, licenses and release notes. See [SIH Core details](docs/SIH_CORE.md), [installation guide](docs/en/INSTALLATION.md), [third-party notices](THIRD_PARTY_NOTICES.md) and [changelog](CHANGELOG.md). The earlier 0.8.0 beta release remains available in Releases.

## Highlights

- Local MP3 library and Direct URL playback; spatial sound, room and underwater acoustics, optional Sound Physics Remastered integration.
- Physical speaker groups and stereo pairs, group/pair volume, Pause/Resume/Seek, chunk persistence and themed interface.
- Server-owned speaker state, playback timeline, permissions, SHA-256 deduplication, bounded transfers and persistent client cache.
- Fixed Stereo Pair channel drift and reduced unnecessary pauses during transfer. See the [verification limits](docs/SIH_CORE.md).

Licensed under [MIT](LICENSE). The MP3 decoder components have separate [LGPL-2.1 notices and source archives](THIRD_PARTY_NOTICES.md).