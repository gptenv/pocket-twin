# Pocket Twin

An experimental Android app for two separate uses on a stock phone. Pick **Work space** for a second set of apps and accounts. Pick **Virtual machine** for a separate ARM64 Android kernel, OS and disk. You can use either feature independently.

| Capability | Android work profile | Local QEMU machine |
| --- | --- | --- |
| Android installation | Shares the Galaxy OS and installed app versions | Imports a pinned ARM64 LineageOS VM |
| Identity | Separate Android user, accounts, app data and Android ID scope | Persistent guest UUID, virtual hardware and guest app data |
| Play Store | Tries to enable the phone’s preinstalled Store and Google services | Depends on the guest image and Google certification |
| Hardware | Android mediates device access through app permissions and policies | Emulated CPUs, VirtIO GPU, keyboard, USB tablet and optional Ethernet |
| Background use | Both spaces run while the work profile is active | Pocket Twin's foreground service hosts native QEMU while the viewer is closed |
| Cellular | Optional managed download to the physical phone on Android 15+ | Outbound network sharing. Host phone drafts require review on the Galaxy. |

There is **no new IMEI or independent cellular handset** here. IMEI 2 is part of the host’s cellular equipment. A guest UUID cannot register it as another phone. The VM has no SIM slot, eUICC, carrier voice, SMS, MMS, RCS, camera, microphone or audio passthrough. It does not impersonate a Samsung model. Use a separate carrier-approved phone or modem if independent network registration is required.

## Start with the APK

Requires Android 12 or later. Built with Android SDK 36, NDK r28c and Java 21. No root, ADB, Google credentials, Termux or Python runtime are required.

Use `pocket-twin-debug.apk` for an initial look. Its application ID is `org.gptenv.pockettwin.debug`. A fresh CI runner creates a different debug signing key, so Android can reject an in-place update. **Choose a stable signed release before entrusting it with persistent managed data or an eSIM.** The release ID is `org.gptenv.pockettwin`. An APK marked `unsigned` cannot be installed until signed. The two app IDs use separate private guest storage.

### Create a work space

1. On a personally owned device open **Pocket Twin → Set up work profile**. Read Android’s disclosure. Pocket Twin becomes the administrator of the new work profile only. It never requests device ownership or wipes the phone. A current employer profile, device policy or Samsung setup restriction can prevent creation. Keep existing profiles intact.
2. Open the Pocket Twin icon with the briefcase badge. Try **Open Play Store** or **Enable Google apps**, then sign in on this side if offered. Only the system Google packages already in the ROM are enabled. This project includes no Google binaries or managed Play account service. Android, Samsung, Google and individual app publishers decide what runs.
3. Open work apps via **Browse installed apps**. Use **Open personal space**, **Open work space** or the two launcher icons to switch. Compare the displayed Android ID suffixes. App storage remains separate. The underlying package version, modem and hardware are shared.
4. In **Work boundaries**, block copying from work to personal if desired. In Android security settings choose a separate work lock if available. Pause work apps using Android’s work toggle. Pausing stops work apps and notifications. Android can also suspend background apps for battery, memory and thermal reasons.

When uninstalling, back up work data, deal with managed eSIMs first, then use Android Settings to remove the **Pocket Twin** work profile. Removing a profile permanently deletes its local files and apps. Never remove somebody else’s profile to install this.

### Cellular service

For a regular line use **Settings → Connections → SIM manager** on the personal side. Your carrier must support the device and issue the appropriate provisioning code. The app never reads or changes an IMEI.

Inside a Pocket Twin work profile on Android 15 or later, **Work eSIM options** checks the platform eSIM manager and lists only subscriptions downloaded by this administrator. A manual `LPA:1$…` carrier activation code is sent to Android only after confirmation. Automatic switching is off. Follow any Android confirmation and use the phone’s SIM settings to check activation. A successful download does not guarantee the line can be enabled. This feature may be blocked by firmware, management policy or carrier restrictions.

**A real download can consume a one-use code, move a line, affect billing and restrict ordinary removal.** Use a spare line only after checking recovery with your carrier. Record the relevant subscription ID and carrier recovery process before changing anything. If necessary use the same work-side app to remove its managed subscription before deleting the profile. Removing a SIM profile does not cancel billing. If a request is interrupted, check SIM manager before retrying. The app keeps a short result message, never the activation code. No live eSIM was used in development.

## ARM64 Android on a Galaxy

The virtual machine now runs the Android-native C QEMU engine directly from the installed APK. The controller launches the native executable from Android's read-only native library directory, with a small NDK C parent-death launcher. No external terminal service, external-app permission, Python runtime, loopback authentication relay or writable host executable is used. The APK controller and menus remain Java; the CPU engine and Vulkan viewer are native code.

1. Download the [pinned ARM64 LineageOS VM ZIP](https://github.com/jqssun/android-lineage-qemu/releases/download/v2026.12.17/UTM-VM-lineage-24.0-20261217-jqssun-virtio_arm64only.zip) to Downloads. Do not extract it.
2. Open **Virtual machine → Choose guest ZIP**, select that ZIP, and keep at least 5 GiB of storage free. Pocket Twin verifies the ZIP and each disk hash, prepares a separate display overlay and retains the machine UUID.
3. Start with **Balanced**, 3 GiB and native touch. Enable internet sharing if wanted. Choose **Fast** for smaller rendering or **USB tablet and keyboard** for input compatibility. Hardware CPU virtualization is attempted only if the app has access and QEMU can start it. Otherwise QEMU uses multi-threaded TCG, with a larger translation cache when memory allows.
4. **Leave** closes the viewer, not the machine. Reconnect later from the VM page. Use **Send power button** to request guest shutdown. Force stop risks unsaved data. The foreground service displays a notification and holds a partial wake lock during execution. Android may still terminate it.
5. If the display or input fails, reopen **Native VM diagnostics**. The viewer uses private filesystem Unix sockets for RFB frames and direct QMP keyboard, mouse and multitouch events. The C pixel converter writes frame updates directly to the viewer bitmap; the existing host Vulkan renderer presents it.

**Migration:** old Termux guest disks are not deleted or modified. Android's app sandbox prevents the new engine from directly opening those private files. The native version imports a clean guest. Do not uninstall Pocket Twin or clear its app data without backing up its private disks. Android-x86 ISOs are not supported in the native UI; historical Linux/Python fixtures remain in the source tree for regression testing.

**Performance limits:** moving the engine and its control path into the APK reduces control/display overhead, not the fundamental CPU emulation cost. Ordinary non-root Galaxy apps generally cannot use KVM. Vulkan accelerates host-side presentation, not the guest's Android GPU. The guest uses software graphics. NPU acceleration is not a substitute for CPU virtualization or a guest GPU. There is no guarantee of interactive speed, a successful full Android boot on every device, Play certification, an independent IMEI, eSIM or modem passthrough.

## Build and publish

On Linux use JDK 21, Python 3, curl, GnuPG, dpkg, patchelf and the Android SDK/NDK. Set ANDROID_HOME. The native bundle builder verifies the official Termux package repository's signed index and package SHA-256 checksums, resolves ELF dependencies, patches library names and runtime paths for Android APK extraction, and checks 16 KiB ELF segment alignment. It packages only the native executables, required libraries, ROMs and provenance, not the Termux app or shell. The upstream engine is NDK-built QEMU C code; this project does not replace its instruction translator.

```sh
sdkmanager "platforms;android-36" "build-tools;36.0.0" "ndk;28.2.13676358"
bash tools/native/prepare.sh "$(pwd)/build/native-bundle"
export POCKET_NATIVE_BUNDLE="$(pwd)/build/native-bundle"
bash tools/build.sh
```

The build uses NDK Clang, AAPT2, javac, D8, zipalign and apksigner. It supports ARM64 and x86_64 hosts for testing an ARM64 guest. Both variants and SHA-256 files are in out/. VERSION_CODE defaults to 1. Release signing uses POCKET_KEYSTORE (PKCS12, alias pockettwin) and POCKET_KEY_PASSWORD. For main-branch CI use the existing POCKET_KEYSTORE_B64 and POCKET_KEY_PASSWORD secrets; without them, the release artifact is explicitly unsigned. Debug keys from fresh CI runners differ, so an in-place debug update requires the previous key. Keep signing keys private.

Native engine and corresponding-source provenance is retained in the build artifacts. The original controller and native glue are MIT-licensed. The bundled QEMU and its dependencies retain their own licenses. See the bundled notices, signed package index, package lock and source map.

CI runs the historical host QEMU, real Linux guest evdev and Vulkan regression tests, prepares the verified native bundle, builds debug/release APKs, and exercises the embedded native engine, disk utilities, private display socket and direct QMP input in an Android instrumentation test. The historical full LineageOS boot tests are not proof of full on-device ARM64 Android boot in the new native engine. Actual Galaxy performance, full guest boot, graphics drivers, input and network compatibility require physical-device testing. No carrier or eSIM is part of these tests.

### Platform references

* [Work profiles](https://developer.android.com/work/managed-profiles) and [device policy controller setup](https://developer.android.com/work/dpc/build-dpc)
* [Android ID](https://developer.android.com/reference/android/provider/Settings.Secure#ANDROID_ID) and [multi-profile eUICC hardware](https://source.android.com/docs/core/connect/esim-mep)
* [EuiccManager](https://developer.android.com/reference/android/telephony/euicc/EuiccManager) and [managed subscription IDs](https://developer.android.com/reference/android/app/admin/DevicePolicyManager#getSubscriptionIds())
* [QEMU system emulation](https://www.qemu.org/docs/master/system/qemu-manpage.html) and [QMP](https://www.qemu.org/docs/master/interop/qemu-qmp-ref.html)

## License

[MIT](LICENSE) covers Pocket Twin source. QEMU, its bundled third-party libraries, firmware, Android and guest images remain under their respective licenses.
