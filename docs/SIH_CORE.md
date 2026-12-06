# SIH Core candidate checkpoint

## Active hotfix: 1.0.1

Real 1.0.0 testing confirmed upload-gated owner playback and stereo inter-channel drift. Backup: backups/1.0.0-before-hotfix-20261206. The latest client log shows native connection and several minutes with audio=0, then audio=1; it has no transfer-stage timing, so elapsed stage measurements must be added rather than inferred as measured.

Hotfix design: reserve an authorized source/timeline before uploading, start the owner's existing file after metadata preparation, and commit its verified hash to the same reserved timeline. The owner adopts confirmation without recreating its session. Receivers still require full SHA-256 verification. A bounded cumulative-ACK upload window and pull window replace stop-and-wait; byte pacing remains separate from RTT and control packets retain priority. Stereo fixes are isolated to the physical pair: prevent independent PCM cursor skips and synchronize native source start after both queues are attached. No cloud services or progressive unverified audio are introduced.

Status: user tested 1.0.0 in the real profile/server and reported upload wait and pair drift. The 1.0.1 hotfix is a separate candidate, not installed or published. No production server or old cloud infrastructure has been modified.

1.0.1 implementation: RESERVE/RESERVED/COMMIT and WAIT extend the existing bounded codec; snapshot capability bits advertise support. Legacy PLAY and stored source formats remain supported. Reservation anchors survive verified-hash commit, while stop, cancellation, disconnect and crash restoration cannot resurrect incomplete media. Volume/layout changes use existing revisions. Receivers start only after full SHA verification, at current server position. Owner confirmation updates its existing rendering clock instead of restarting the session.

Transport: eight 16 KiB chunks maximum in flight per direction/client; four concurrent server uploads; bounded storage and data queues; one file transfer shared by all heads in a source. Identical concurrent offers wait for the existing verified upload. Per-player default remains 128 KiB/s/direction; new shared aggregate cap is 512 KiB/s. Pacing retains fractional tick credit, rotates service order, prioritizes control and reduces data under tick/ping pressure. No every-head upload and no unbounded whole-file buffering.

Physical pair: the decoder ring now backpressures fast readers instead of silently advancing the slower cursor. Closing one endpoint does not terminate the other decoder. Only physical pairs use 500 ms preparation (four native 100 ms buffers plus a reserve), joint OpenAL start, and late-PCM discard after a silent underrun. Normal group ring/timeline behavior is unchanged. Resume cannot bypass an unreleased pair barrier; rejected native sound starts release their pending slot on the sound executor.

Measurements (2026-12-06): controlled OpenAL 48 kHz impulse test reproduces 960 frames / 20 ms skew with independent starts; joint start, 16 pause/resume cycles and recreated streams at 2 s / 60 s offsets measure 0 frames of inter-channel skew. This is loopback evidence, not a measurement of two live players or continuous multi-hour playback. Real local MP3s (4.94, 10.44, 12.18 MB) prepared initial stereo PCM in 92, 8, 8 ms; metadata 20, 6, 3 ms; 60 s decoder seeks 443, 328, 332 ms. No audio device/Minecraft was launched for the file probe. The client log labels session scheduling time separately from actual audible start.

Transfer model: at RTT 250 ms, 50 ms server ticks and 20 ms client dispatch, a 5 MB file at configured 128 KiB/s improves from 91.795 s / 53.19 KiB/s stop-and-wait to 37.945 s / 128.68 KiB/s with the bounded window. Rates 128/256/512/1024 KiB/s and sizes 1/5/10/20/30 MB are covered. At high configured rates the eight-chunk window still caps modeled throughput near 418 KiB/s at this RTT; this is intentional bounded backpressure, not a live-server throughput claim. Actual local file/codec/SHA transfer tests cover every size separately. Reports: build/reports/native-transfer-measurements.csv, physical-pair-signal.txt, local-audio-stages.csv.

Progressive remote audio is deferred: a final SHA-256 alone cannot verify a prefix. Safe progressive support needs an authenticated chunk manifest and decoder/cache lifecycle changes. Owners no longer wait for that transfer; remote playback keeps whole-file verification and current-position joining.

Final hotfix verification: both offline builds passed; 162 root tests, 0 failures, 0 skipped, including actual OpenAL loopback. Paper's own module has no separate tests; its dependency-free authority is tested by the root suite. Review against the saved 1.0.0 source caught and corrected early-resume barrier bypass, abandoned reservations, superseded transfer cleanup and stale-state adoption. Artifacts/evidence: releases/1.0.1-native-candidate-20261206. No game clients/server were launched. Manual verification still required: immediate audible owner start at 25% upload, uninterrupted confirmation, two-player current-position join, stereo channels after pause/seek/chunk reload, cancel/switch during upload, repeat playback with no transfer, and server frame/tick behavior during concurrent transfers.

## Implemented

- Nonce handshake and automatic Fabric/Paper plugin-channel discovery; reconnect and local fallback.
- One server-authoritative source registry: ordered coordinates, dimensions, physical groups, stereo L/R endpoints and gains, title, volume/radius, explicit transport commands and monotonic timelines.
- Separate settings and timeline revisions. Volume changes do not restart sessions. Old/duplicate commands and state revisions are ignored. Delayed file work is scoped to the current connection and user operation.
- Automatic consented MP3 upload; SHA-256 deduplication; bounded upload/download windows per client (1.0.1). Four concurrent server uploads maximum. Size limit 30 MB. No whole-file buffering.
- Storage worker queues are bounded (client 64, server 128). Server data queues are separate from clock/control traffic. Transfer pacing defaults to 128 KiB/s per player/direction; disk quota defaults to 512 MiB. Both configurable in plugins/SIHCore/config.yml.
- Atomic verified files and snapshots; incomplete uploads expire; startup removes abandoned staging files. Original music folders are never pruned. Client LRU cache: cache/speakersinheads-native, default 512 MiB, configurable via nativeCacheMiB in client.properties. Active tracks are pinned.
- State survives reconnect/server restart. Group/pair layouts can be saved before choosing an MP3. Actual block destruction removes the corresponding source/member; chunk unloading does not delete server state.
- Permissions: sih.use, sih.listen, sih.publish, sih.upload, sih.create, sih.control (default true); sih.admin (default op). Ownership is enforced on the server. Native access relies on the server's admission and permissions policy; OpeNLogin integration has not been tested. SIH Core is not a replacement login/authentication plugin.
- Settings / Multiplayer uses the current server and contains connection status, sharing consent, transfer progress, source count and Local Mode. No URL, room or invitation entry.
- Old cloud classes/UI are compiled only into the legacy regression-test source set, excluded from the native runtime and sources JARs. No Cloudflare/B2 operations are performed by native sessions.

## Localized audio fix

Native group clock binding: local groups deliberately start their clock after decoder preparation. Native shared groups instead receive an optional monotonic authoritative position supplier, so preparation time does not freeze their master position. The existing ring/member playback mechanism consumes that supplier; local groups keep their original clock path. This is not a measurement of final hardware latency or a claim of 25 ms cross-client sound alignment.

PhysicalStereoSession previously retained no reference to its eager opening future. Stopping before Minecraft requested a stream could orphan a PCM queue. The session now releases both sides on late completion and suppresses duplicate rebind attempts while opening. Existing OpenAL/PCM/group timing paths are preserved.

The previous 76-file log investigation found 134 rebind records, 155 diagnostics reporting underruns and an access violation in alBufferData on SoundEngineExecutor. Counts include normal startup/chunk recovery. A native crash cause cannot be established from the available stack alone. No crash-fix claim is made.

## Historical 1.0.0 verification

Final local verification (2026-12-06): both builds pass through Build-SihNative.ps1 in offline mode. Root suite: 154 tests, 0 failures, 0 skipped; the OpenAL loopback test ran. Runtime JAR inspection found zero legacy cloud/CloudScreen classes. Source review used the pre-native backup because this working directory has no .git checkout. Current Paper source was also checked for channel advertisement and dimension-key mapping; no running Paper/Fabric connection was exercised.

Root Gradle tests include server authority + two independent replicas over the exact binary codec, upload/download integrity, deduplication, ownership, stale/duplicate events, pending controls, clock skew and RTT 30-250 ms, accelerated clock/session tests, native Fabric payload codec, actual bounded client executor saturation, restart persistence and stereo opening cleanup. Existing OpenAL loopback is explicitly enabled, not skipped. These are automated/component tests, not two running Minecraft clients.

Build both artifacts, using the existing project dependency cache:

```powershell
& '<project checkout>\tools\Build-SihNative.ps1' -Offline
```

The sandbox's externally held Gradle journal required a separate copied cache for local verification. To use it explicitly:

```powershell
& '<project checkout>\tools\Build-SihNative.ps1' -Offline -GradleCache '<project checkout>\.gradle\native-validation'
```

Artifacts: build/libs/speakersinheads-1.0.0.jar and sih-core/build/libs/sih-core-1.0.0.jar. Java 25; Paper API 26.3.build.272-stable. No version downgrade or removed transitive dependency.

## Historical hosting note / remaining game verification

Earlier hosting research noted Aternos upload restrictions (https://support.aternos.org/hc/en-us/articles/360027235831-Uploading-files-and-FTP-access). The user has since reported installing and testing SIH Core; no hosting migration or catalogue submission is part of this hotfix.

On an accessible Paper 26.3 test server: two players with different libraries; consent and first upload; four-head group; distinct stereo channels; rapid pause/resume/seek/stop during transfers; L/R swap; separate simultaneous songs; late join; chunk return; restart; permissions; Local Mode; normal local MP3/Direct URL. Check actual sound and frame times. The editor/Flashback and video export are outside this native stabilization change.
