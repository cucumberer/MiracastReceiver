# TV360 Cast+ fork

## Goal and constraints

Develop `cucumberer/MiracastReceiver` as a Cast+-only Android TV receiver for Huawei’s native Wireless Projection. Keep ordinary LAN operation available. The primary experiment is a routerless TV-hosted network with an ordinary Wi-Fi client. Wi-Fi Direct peer negotiation is a separate experiment.

- Receiver reported by the owner — Viettel TV360 IP151N (VNTG0), Android TV 14, Linux 5.15.170, firmware `UKG3.250826.001.251219cac2c31`.
- Sender — Huawei MatePad 11.5 S TGR-W09, HarmonyOS, native Cast+.
- The owner has a TV remote and tablet, no ADB, root or desktop. Keep the entire setup, recovery and diagnostic flow usable with a D-pad. Do not require another app for P2P.
- **Never start native Miracast/WFD advertisement.** Avoid the old `WifiDirectManager`, WFD server, root helpers, WFD information elements, hidden platform methods, Wi-Fi resets and custom Miracast mDNS. Do not bring back other receivers through boot, retry, name changes or teardown. Keep P2P and hotspot operations explicit.
- Use the existing checkout in each isolated cloud task. Do not create a worktree unless explicitly requested. Preserve user changes and vendor binaries.

## Evidence from the owner, before the migration

| Experiment | Observed outcome |
| --- | --- |
| Original Miracast initialization | TV360 Wi-Fi switched off. The specific call responsible is unknown. |
| WiFi Direct + on the same hardware | Peer discovery and P2P connection succeeded. |
| Patched Cast+-only build on ordinary Wi-Fi | Screen and audio streamed successfully. This is the regression baseline. |
| Samsung A34 as an intermediate hotspot | Streaming lagged. The cause was not isolated. |
| Negotiated Wi-Fi Direct link | Cast+ discovery failed even after correcting receiver IP detection. |
| Experimental autonomous group build | App crashed on startup. No device stack trace was available. |

## TV360 hardware baseline — Build 6

The owner tested [castplus-v1.2.19-6-1](https://github.com/cucumberer/MiracastReceiver/releases/tag/castplus-v1.2.19-6-1), commit `3a6a17e`. Preserve this APK for rollback. The devices and firmware are listed above.

| Test | Confirmed result |
| --- | --- |
| 1. Launch and LAN | Passed. The previous startup failure did not recur. |
| 2. Create group on TV | **Routerless Cast+ works.** The TV was Group Owner. The MatePad joined through ordinary Wi-Fi and native Cast+ streamed picture and sound. No intermediate hotspot was needed. Use this mode first. |
| 3. LocalOnlyHotspot | SSID visible. MatePad timed out joining. No additional event appeared on the TV during the attempt. No successful IP connection was reported. |
| 4. Negotiated Wi-Fi Direct | The photo shows discovery starting at 11:43:45, then two and three peers. At 11:44:01 the invitation failed immediately with `P2P 0`. Wi-Fi and P2P feature flags were true, with SDK default priority, no local IPv4 and `WAITING_NETWORK`. No invitation acceptance or established group was shown. |

The successful group's interface name, IP, exact SDK selection and latency were not reported. Do not assign success to any one SDK change. Test 4 stopped before Cast+ discovery, unlike the older negotiated-link experiment.

### Follow-up and open hypotheses

- Android’s `WifiP2pManager.ERROR` (0) is generic. The photograph cannot establish a permission failure. In [Android 14 WifiP2pServiceImpl](https://android.googlesource.com/platform/packages/modules/Wifi/+/android-14.0.0_r1/service/java/com/android/server/wifi/p2p/WifiP2pServiceImpl.java#3118), inactive-state STOP_DISCOVERY can flush the supplicant peer cache. CONNECT validates the peer and stops discovery internally. Build 6 explicitly stopped discovery just before CONNECT. Loss of peer state is a plausible cause, unconfirmed on Viettel firmware.
- The follow-up refreshes the peer by address during the active scan and lets CONNECT stop discovery. Expired and disappeared peers require reselection. Explicitly stopping discovery remains appropriate for autonomous group creation. Test 4 again within the 45-second scan and record whether Android accepts the request, whether a group forms, the role, local IPv4 and then Cast+ discovery.
- Android 14’s public LocalOnlyHotspotCallback reports start, stop and failure of the hotspot itself. There is no per-client association or DHCP callback here. The timeout stage is unknown. Record the security mode and TV interface diagnostics and the last Wi-Fi status on the MatePad. Additional diagnostics do not establish a fix for Test 3.

Record new results here with the build reference, firmware, network topology, role, interface, address, observed SDK states and whether picture and audio both worked. Never record passwords, PINs or device identifiers.

## Source and crash investigation

- Before migration, fork commit `b0d0581` contained 1.2.19 sources but its workflow fetched `weekdayjast/MiracastReceiver` v1.2.15 and rewrote Kotlin, XML and Gradle via Python. See `git show b0d0581:.github/workflows/castplus-only.yml`. Commit `189be99` shows the preceding IP change. Local upstream release history includes `3976a98` (1.2.15) and `7d4708c` (1.2.19).
- The old workflow inserted three controls only in `res/layout/activity_main.xml`. It bound them unconditionally after `initViews()`. The `layout-sw480dp-land` and `layout-sw600dp-land` resources lacked those IDs. A null button dereference on either TV layout happens before any create-group action. This is a confirmed source defect and a strong explanation of the reported crash. The actual TV exception and resource choice remain unconfirmed.
- The fork now builds its checked-in 1.2.19 source. Its Cast+ JAR and native inputs match the 1.2.15 release commit. Keep the newer playback-session ownership and SDK audio focus handling. The current constructor takes only a context. Avoid copying old patches literally.
- `ui/MainActivity.kt` uses view binding. All three layouts have the same required controls including `open_direct`. `ui/DirectActivity.kt` uses a single layout. A JVM resource regression test checks every launcher variant. Update all variants together.
- The upstream README and other protocol docs include legacy workflows. The active implementation and CI live in this fork. The Android Gradle root is the nested `MiracastReceiver/`. Kotlin paths below are relative to `app/src/main/java/top/jast/miracastreceiver/`.

## Runtime design

- `service/CastReceiverService.kt` owns Cast+, notification stop, delayed IP startup and the direct network controller. Both boot and Cast+ default off. Repeated starts and permission grants use the same receiver. An enabled receiver can use a local IPv4 without an internet route. `utils/NetworkUtils.kt` keeps the default LAN first with P2P as a fallback. The Direct screen separately identifies the group interface even with concurrent LAN.
- `direct/P2pSession.kt` opens an Android Wi-Fi Direct channel only after a user action. Discovery uses public peer queries and broadcasts. Negotiation uses push-button confirmation with GO intent 14, which is a preference. Autonomous creation uses `createGroup`. Wait for group information and an address. Action success alone only acknowledges a request. Never assume a fixed subnet or use a remote owner address as the client TV’s address.
- `direct/DirectController.kt` owns operation timeouts, group monitoring, peer state, channel recovery and the hotspot reservation across activity transitions. Existing groups are inspected and never silently replaced. Disconnect explicitly requests group removal or invitation cancellation. Service cleanup closes its channel and releases its hotspot. Inspect the group again if Android retained it.
- `direct/LocalHotspot.kt` uses LocalOnlyHotspot on Android 8+. This may interrupt the TV’s Wi-Fi and firmware may reject it. Android supplies credentials but no interface through the reservation. `DirectLinks.kt` infers an interface only for a single newly visible wireless IPv4 candidate. Ambiguous results leave discovery on the SDK default. No internet sharing is required.
- Android 13+ P2P uses Nearby Wi-Fi devices with `neverForLocation`. Earlier versions request coarse and precise location together. The existing Huawei adapter also requires precise location on Android 13+. Location services may need to be on for peer scans. Keep permission denial recoverable.
- `util/Diagnostics.kt` keeps 80 recent explicit events. The uncaught exception handler saves bounded stack frames, causes and recent events under app-private no-backup storage, then chains to Android’s handler. The UI and Nearby process have separate files on TV360. Android 11+ exit history can also report native crashes and ANRs. Native stack traces are not captured by the JVM handler. Clearing saved reports does not erase Android exit history. Do not log exception messages, SDK payloads, SSIDs, passphrases, PINs or peer IDs. Live diagnostic text is primarily English.

## Huawei interface investigation

Confirmed by inspecting the bundled JAR with JDK 17 `javap -p -c` and the compiled APK with `dexdump -d`:

- `PlayerClient.setDiscoverable` receives a `DeviceInfo`. The app’s displayed IP is not an argument. The SDK’s Nearby network helper (`com.huawei.connection.nearby.d`) tries eth0, wlan0, eth, wlan, then other interfaces by default. A P2P broadcast path in `NearFieldManagerImpl$1` specifically looks for the prefix `p2p-p2p0-`. A SoftAP path references wlan0.
- The public `DeviceInfo.setNetworkPortPriority(ArrayList<String>)` supplies ordered interface names. The discovery code reads the list, forwards it to Nearby, and can call `nativeSetNetworkPriority` and `nativeNotifyNetworkStateChanged`. System priority can override the list. `DeviceInfo.equals` ignores priority, so a name refresh alone is unreliable for switching links.
- `castplus/DiscoveryNetwork.kt` and `CastPlusReceiver.kt` request the observed interface for the embedded sink only. Default LAN leaves the list null. If Huawei Kit Framework is installed, leave selection to that SDK. Rebind on a changed preferred link or explicit retry, deferring during pairing, playback and disconnection. Keep `PlayerSinkService` local and `NearFieldManagerService` in `:castplus_nearby` because the latter can terminate its own process. Preserve the Android 11+ network watcher compatibility library loaded before the SDK in both processes.
- The D8 stack-map warnings originate in the unmodified JAR. A host test instantiating `DeviceInfo` failed JVM verification at its Parcel constructor. Keep the real SDK test in `androidTest` after D8 compilation. Never turn off JVM verification.

Hypotheses to test on hardware — an unexpected P2P interface name, concurrent LAN preference, OEM priority, broadcast timing, multicast filtering or sender network policy may explain discovery failure. A ready SDK means the request was accepted. It does not prove which interface native sockets used or that the tablet discovered the TV. A successful P2P link alone does not demonstrate Cast+.

## Cast+ video requests and measurements

- The owner confirmed picture and sound on Build 6. No negotiated dimensions, measured frame rate or bitrate were recorded. Build 7 (`f5f0a4b`) was published for peer and hotspot investigation. Hardware results for its changes are pending.
- `javap -p -c` on the checked-in JAR shows that the embedded HiSight manager validates nonzero FPS from 30 through 60 and nonzero target bitrate from 500,000 through 20,000,000 bits/s. It caches the capability for the connection. `DisplayInfo` exposes video width and height. Actual source FPS and bitrate remain unknown. Accepting a request does not guarantee playback at that rate.
- Open **Cast+ video** in the gear menu or Direct screen. Preserve the existing automatic selection, 30 FPS and automatic bitrate (5,242,880 / 10,000,000 / 16,000,000 / 20,000,000 bps by pixel count). Stats default to on demand. Settings are saved together and used on the next connection. The dialog does not stop Cast+ or change networks.
- `castplus/CastPlusVideoProfile.kt` bounds manual choices to the TV display mode and the selected 16:9 box, retaining aspect ratio and rotation. Prefer resolution, then request 60 only when an AVC decoder reports support for that size and rate. The alternative is 30 FPS at that size. The SDK rejection path tries 30 FPS, automatic bitrate at the chosen resolution, then the original defaults, skipping duplicate requests. A manual bitrate is a target in whole Mbps from 1 to 20. The preview is a local calculation.
- `ui/CastPlusPlayerActivity.kt` toggles live stats with Left or Info. The requested profile is captured at connection time. Stream size comes from SDK connection and resolution events. Rendered FPS estimates TextureView updates per elapsed second while visible and playing. Callback coalescing, static content and display refresh can affect it. No access to encoded frame counts or measured transport bitrate is implied.

### Build 8 frame rate investigation

- **Owner observation** — On [Build 8](https://github.com/cucumberer/MiracastReceiver/releases/tag/castplus-v1.2.19-8-1) (`22b4805`), the owner reported 720p and 5 Mbps, with **Requested** showing 30 FPS and **Stream** reaching about 20 FPS during continuous fast scrolling or gameplay. The selected FPS setting, exact negotiated dimensions, measured bitrate, TV refresh rate and network path for this run were not recorded. No 60 FPS request has been confirmed on this hardware.
- **Code and host checks** — At 720p and 5 Mbps, the profile selector requested 30 or 60 FPS according to the simulated decoder and settings. The counter returned 20, 30 and 60 for the respective synthetic update counts in one-second intervals. The embedded SDK writes the requested FPS in `his_video_formats` and also parses an FPS field during RTSP negotiation. Build 8 cannot show the sender's encoded frame count. A fixed 20 FPS limit or a specific bottleneck remains unproven.
- **Follow-up** — The owner reported unstable, laggy playback and could not photograph the moving overlay. No new requested FPS, measured rate, topology or audio behavior was confirmed. Do not treat 20 FPS as a stable cap or assume the suggested 60 FPS request was applied.
- **Next comparison** — Use continuous scrolling for about 20 seconds with the overlay hidden. Read **Wi-Fi Direct & diagnostics → Last playback** after disconnecting. No photo is needed. A lower-load experiment is 720p, 30 FPS, 3 Mbps on the same link. Compare it with 720p, 30 FPS, 5 Mbps before changing FPS or network. A change in playback would justify further investigation. The sender, link, decoder and rendering path are still possible factors.

### Last playback diagnostics

- `castplus/PlaybackSummary.kt` tracks visible, playing intervals with a ready surface, independent of the live overlay. It saves the actual SDK request, a rate fallback if applicable, latest valid stream size, display refresh rate when known, active duration, mean rendered FPS, range of roughly one-second samples and video update gaps of at least 250 ms. Include a trailing gap after the last update, exclude time in the background or paused, and never count pre-first-frame time as a gap. Static content and delayed UI callbacks can cause gaps. This cannot measure end-to-end delay or count encoded frames lost in transit.
- The bundled SDK forwards `EVENT_ID_NETWORK_QUALITY` (4013) through `DisplayInfo.networkQuality`. Record the worst recognized grade and count exception alerts separately. Android 10+ can supply the observed group frequency via `WifiP2pGroup.frequency`. Neither signal establishes which sockets used the group or proves a Wi-Fi issue. Missing observations must stay unknown.
- `util/Diagnostics.kt` writes one aggregate snapshot to app-private no-backup storage about every ten seconds and when measurement stops. Load and clear it separately from crash reports. A process kill may leave only the last checkpoint. Never capture frames, credentials, device names, network names or raw SDK event payloads in this file.

## USB file playback experiment

- **Owner evidence** — MTP Host is installed on the TV360. A VLC 3.6.5 photo shows a touch-only swipe dialog for switching away from the Android TV UI. The VLC source disables D-pad confirmation there. The owner needs playback from MatePad storage over USB, including styled ASS subtitles. No successful system file picker access, USB throughput or large-file playback has been reported.
- **Background operation** — Build 10 (`23d9942`) tied manual USB sharing to the casting service. The owner subsequently requested automatic operation without launching the main receiver. `service/UsbFtpService.kt` now owns the bridge as a separate, private `connectedDevice` foreground service. A one-time opt-in enables sticky monitoring on boot, quick boot and package replacement independently of the Cast+ preference. Never start the main screen or casting for USB. Manual use still works. Stop and disable cancels sharing and clears auto-start.
- **First connection** — The USB chooser can route an attachment to `ui/UsbAttachActivity.kt` directly. Verify the device against UsbManager, the MTP interface and actual USB permission. Offer the opt-in on first use or via USB files if the chooser is absent. Android can require permission after each replug. `mtp/UsbAutoScan.kt` allows time for the USB chooser, requests access once per detected attachment, retries busy or locked devices with capped delays and permits explicit retries. Removing all drives closes the listener. Only automatic mode keeps monitoring for reconnection.
- **Access** — Both control and passive data sockets bind only 127.0.0.1, with control port 21 then 2121. Anonymous access allows other TV apps to read these devices. No active FTP, LAN binding, upload, deletion, mount, media conversion, full-file copy or all-files permission. Device labels use MTP_ and eight SHA-256 hex digits. Connection-based labels may change when serials are unavailable. Keep serials, document names, paths and FTP commands out of logs.
- **USB transport** — `mtp/UsbPipe.kt` claims only the MTP interface through public USB Host APIs after checking Android permission. Other MTP clients may already own the interface. `MtpProtocol.kt` uses one serialized bulk session per device. The public MtpObjectInfo compressed size can be a 32-bit placeholder. Read the UINT64 ObjectSize property (0xDC04) and use GetPartialObject64 (0x95C1) when advertised. Reject unsupported large-file reads instead of wrapping offsets. Each transfer has two 1 MiB buffers and can overlap USB reads with socket writes. A 20-second directory cache reduces metadata traffic from repeated REST and RETR operations.
- **Host verification** — Unit tests use scripted MTP packets, including split headers, errors and 64-bit offsets, plus real loopback FTP sockets and generated file content. An independent host test with Python ftplib, curl and FFmpeg used an MKV with video, AAC audio and an ASS track. A resumed download matched its source suffix. Decoded video frame checksums after seeking matched the original. This does not establish hardware throughput, subtitle rendering on TV or HarmonyOS support for the Android MTP extensions. The earlier 5–20 MB/s range was an estimate.
- **Offline evidence** — A Linux network namespace with only loopback and no default route passed file transfer, resumed MKV playback and byte comparisons around and above 4 GiB using simulated USB content. This verifies FTP offline on the host. Player network menus, TV360 startup policy, USB grants and HarmonyOS file access still need hardware tests.
- **TV test** — Follow the USB section of README.md. With Cast+ disabled and no LAN or Wi-Fi, enable automatic startup, reboot with and without the tablet attached and open the player directly. Check that the TV can discover storage after unlocking, removal closes FTP, reconnect restores it and disabling prevents restart on boot and replug. Record any chooser or permission prompts. Test one small file and one over 4 GiB. Record the reported read capability, sequential MB/s, seek latency and whether the 4 GiB read succeeded. Check seeking both directions in the player, embedded and adjacent ASS subtitles and the original LAN Cast+ baseline. Treat slow devices, USB contention and lack of 64-bit commands as possibilities until observed.

## Remote-only test sequence

1. Keep the last working LAN APK. Debug keys can differ between CI runs and cloud builds. If Android rejects an update, a clean install may be necessary. Uninstalling clears preferences and crash reports. Photograph diagnostic text first, excluding credentials.
2. Launch on ordinary Wi-Fi. Verify Wi-Fi stays on. Enable Cast+ in Settings or **Wi-Fi Direct & diagnostics**, grant permission and retry. Confirm discovery, approval, picture, sound, stop and reconnect. Keep the receiver visible for pairing.
3. Select **Create group on TV**. Wait for Group Owner, SSID, password, interface and IPv4. On MatePad use ordinary Wi-Fi settings, join that SSID and stay connected without internet. Open native Wireless Projection. Record whether the TV appears and whether authentication and playback succeed. If possible isolate the test from any concurrent LAN.
4. If discovery fails, inspect **Logs & crash history**. Compare **Retry Cast+ discovery**, **Use SDK default order** and **Prefer direct interface** on the same link. Note requested priority, visible interfaces and SDK events. Change one variable at a time.
5. Disconnect. For negotiated P2P separately, open Wi-Fi Direct on the peer, select **Discover peers**, **Choose peer**, accept the invitation, and note the actual role and addresses. Use **Show current group** after a restart. Disconnect before switching modes.
6. If GO credentials are hidden or native discovery still fails, try **Start local hotspot** and join via ordinary Wi-Fi. Check picture, sound, latency and reconnection. Stop the hotspot and repeat the original LAN test. Inspect saved crashes after relaunch. Never require root or ADB.

## Build, verification and distribution

Use JDK 17, Gradle wrapper 8.11.1, Android SDK 36, Build Tools 34.0.0, NDK 27.0.12077973, CMake 3.22.1 and platform-tools. The cloud setup provides `/workspace/miracast-env.sh`, Android and Gradle caches, writable user paths and Temurin. Source it in each new shell. It changes directory to the nested Gradle root. Outside Cloud, set JAVA_HOME and ANDROID_HOME and enter that directory manually.

```bash
. /workspace/miracast-env.sh
bash gradlew --max-workers=4 :app:testDebugUnitTest :app:assembleDebug :app:assembleDebugAndroidTest :app:lintDebug
python3 ../tools/verify_castplus_apk.py app/build/outputs/apk/debug/*universal*.apk
"$ANDROID_HOME/build-tools/34.0.0/apksigner" verify app/build/outputs/apk/debug/*universal*.apk
```

- Check `app/build/test-results/testDebugUnitTest/`, `app/build/reports/lint-results-debug.txt` and `app/build/outputs/apk/debug/`. The migration build passed 174 host tests including fake-radio transitions, delayed DHCP, credentials, permissions, interface selection and layout regression tests. Lint passed with warnings. Android tests compiled only. The cloud has no paired TV360 or MatePad. Build 6 CI and the published APK were verified on GitHub. Live casting results above came from the owner.
- `tools/verify_castplus_apk.py` checks the source JAR and 22 vendor native files against recorded SHA-256 values before comparing packaged library names for both ARM ABIs. AGP strips symbols. Each ABI should contain 11 vendor libraries and `libcastplus_network_compat.so`. Exclude `libwfdctl.so`, including stale outputs. Legacy host tests in `tools/test_wfdctl.py` exercise simulated sockets only.
- `.github/workflows/castplus-only.yml` builds the triggering fork commit on source/build/workflow pushes or manual dispatch. Keep the tests, verification, artifact upload and prerelease of `CastPlus-Only.apk` targeting the triggering SHA. No upstream checkout or source patch generation belongs in CI. The automatic release uses the repository token and a debug-signed universal APK. See `MiracastReceiver/app/libs/CASTPLUS-SDK.md` for provenance and unresolved vendor distribution terms before publishing. Never embed keys or tokens.
