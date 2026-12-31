# Pocket Twin

An experimental Android app for two separate uses on a stock phone. Pick **Work space** for a second set of apps and accounts. Pick **Virtual machine** for a separate ARM64 Android or Android-x86 kernel, OS and disk. You can use either feature independently.

| Capability | Android work profile | Local QEMU machine |
| --- | --- | --- |
| Android installation | Shares the Galaxy OS and installed app versions | Imports a pinned ARM64 LineageOS VM or boots an Android-x86 ISO |
| Identity | Separate Android user, accounts, app data and Android ID scope | Persistent guest UUID, virtual hardware and guest app data |
| Play Store | Tries to enable the phone’s preinstalled Store and Google services | Depends on the guest image and Google certification |
| Hardware | Android mediates device access through app permissions and policies | Emulated CPUs, VirtIO GPU or VGA, keyboard, USB tablet and optional Ethernet |
| Background use | Both spaces run while the work profile is active | Termux hosts QEMU while the viewer is closed |
| Cellular | Optional managed download to the physical phone on Android 15+ | Outbound network sharing. A guest web form can prepare a call or text for review on the Galaxy. |

There is **no new IMEI or independent cellular handset** here. IMEI 2 is part of the host’s cellular equipment. A guest UUID cannot register it as another phone. The VM has no SIM slot, eUICC, carrier voice, SMS, MMS, RCS, camera, microphone or audio passthrough. It does not impersonate a Samsung model. Use a separate carrier-approved phone or modem if independent network registration is required.

## Start with the APK

Requires Android 12 or later. Built with Android SDK 36, NDK r28c and Java 21. No root, ADB, Google credentials or Termux are required to open the app. Only the VM needs Termux.

Use `pocket-twin-debug.apk` for an initial look. Its application ID is `org.gptenv.pockettwin.debug`. A fresh CI runner creates a different debug signing key, so Android can reject an in-place update. **Choose a stable signed release before entrusting it with persistent managed data or an eSIM.** The release ID is `org.gptenv.pockettwin`. An APK marked `unsigned` cannot be installed until signed. Avoid putting both builds in control of the same Termux directory.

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

This experimental target uses the QEMU `virt` board, four virtual ARM CPUs, 720 × 1280 software graphics and UEFI. Guest apps use TCG and Mesa software graphics. The viewer can use the host GPU to present their frames. Even with an ARM host, first boot and app compilation can be very slow. Use the personal side. The two guest types use separate disks. Power down one before starting the other.

1. Install [Termux](https://github.com/termux/termux-app#installation) from its official GitHub releases or F-Droid. In Termux run the commands below, then grant storage access if using Downloads.

   ```sh
   pkg update
   pkg install python qemu-system-aarch64-headless qemu-common qemu-utils android-tools
   mkdir -p ~/.pocket-twin ~/.termux
   termux-setup-storage
   ```

2. Set `allow-external-apps = true` in `~/.termux/termux.properties` and run `termux-reload-settings`. In Pocket Twin choose **Virtual machine → Grant Termux access**. Grant this only to a build you trust. Command access allows reading and modifying your Termux files.
3. Download the [ARM64 virtual machine ZIP](https://github.com/jqssun/android-lineage-qemu/releases/download/v2026.12.17/UTM-VM-lineage-24.0-20261217-jqssun-virtio_arm64only.zip) from [jqssun’s third-party LineageOS build](https://github.com/jqssun/android-lineage-qemu/releases/tag/v2026.12.17). The ZIP contains 1.12 GB of compressed VM files for VirtIO ARM64-only hardware. Google Play availability and certification are unverified. Consider the source before trusting it with accounts. Leave the ZIP intact under its original name in Downloads, or place it in Termux at `~/.pocket-twin/arm64.zip`. An ARM GSI alone or a Samsung firmware image cannot replace the VM.
4. Choose **3 GiB** initially and **Start ARM64 Android**. The first run verifies the ZIP and the two disks, ignores the UTM settings and imports into `~/.pocket-twin/arm64/`. The ZIP SHA-256 is `0368b4352f31998647d48e1ddb6a907ac455fa4167751993f562070e669791a4`. These checks detect a different download. They do not establish the trustworthiness of the build.
5. Leave at least 3 GiB free after the download and allow more for first boot and app data. The sparse user disk can grow to 16 GiB. Inspect `~/.pocket-twin/latest.log` in Termux for launch errors. **Leave** disconnects the display. **Reconnect to display** returns to the running guest. A second launch while a guest is active will reconnect to that guest.
6. To back up, shut down Android, wait for QEMU to exit, then copy the entire `~/.pocket-twin/arm64` directory, including the base, display overlay, user disk, firmware variables and machine UUID. The startup logic never reimports over this directory. A force stop can corrupt the guest.

### Upgrading a black-screen ARM64 installation

1. Shut down the guest and wait for QEMU to exit. **Leave** only closes the viewer. Back up the whole ARM64 folder if it contains important data.
2. Install the APK signed by the same key. In Termux run `pkg install qemu-utils`. Keep the original disks and UUID in place.
3. Choose **Start ARM64 with display recovery** for one offline launch with Canvas, 3 GiB, a 720×1280 virtual panel, software CPU emulation and native input. A running VM keeps its launch settings. If prompted, reconnect with Canvas and shut it down first. Recovery reuses the guest disks and leaves your preferred renderer and input settings alone.
4. Let the boot menu count down. The boot stage and elapsed viewer time should stay visible on a black frame. App compilation can take several minutes. The lock screen can take another minute or two to appear after Android reports boot completion. If the viewer then suggests the guest **Power** key, try it once. **Guest controls → Boot and input diagnostics** shows whether the decoded image contains visible pixels.
5. For a regular boot, shut down the guest, select **Balanced** and choose **Start ARM64 Android**. If Ultra changed Android's stored display settings, select **Android controls** and let the guest ADB connection finish to restore them. Display recovery alone leaves those Android settings intact.

### When the viewer cannot connect

An older build could show “No display” after switching apps during startup. A blank guest with a boot progress indicator means the viewer has already connected. Changing the renderer only affects frames after that connection.

* If you are returning to a live guest, tap **Reconnect**. A reconnect never opens another copy of the disk. The viewer can now attach during import and shows the current stage while it waits.
* To use an updated runtime, power down the old guest first, then choose **Start ARM64 Android**. Keep the existing ARM64 folder, including the overlay. Never remove the lock or disk files to try to free a running VM.
* If the VM stopped, run `tail -n 25 ~/.pocket-twin/latest.log` in Termux. The log records when the runtime starts listening, the viewer authenticates, the QEMU monitor becomes ready and the private display connects. It also records the QEMU exit status when the runtime survives the exit. A previous `-mon` deprecation warning by itself does not mean that QEMU failed.
* If the log ends before a new launch or Termux was closed, check `ps -A -o pid,ppid,stat,comm | grep -Ei 'python|qemu'`. A Python process alone does not identify a running guest. If QEMU was killed with signal 9, try closing other apps and selecting **2 GiB**. The signal alone cannot identify why it was killed.

### Display settings

The toolbar shows **Vulkan** after the phone presents its first Vulkan frame. Tap the renderer button to switch to **Canvas** or back to **Vulkan**. The choice persists and applies to either guest architecture. **Refresh** reconnects the viewer and requests a full frame. Use it if an image gets stuck after returning from another app.

Vulkan uploads the decoded RGBA screen, scales it to fit and presents it on the phone. If the GPU, surface or swapchain is incompatible, the viewer falls back to Canvas. Guest apps still render on the emulated CPU. This build provides no Vulkan device passthrough and makes no promise of faster 3D games or app startup. The NPU is used for neural network inference on supported phones and is outside the display path.

### Touch and keyboard

Shut down the previous VM before starting it with the updated APK: closing the viewer does not restart the Termux runtime. Pocket Twin binds its virtual VirtIO multitouch and keyboard devices to the guest display, while the USB tablet and USB/PS2 keyboard remain separate compatibility devices. Older QEMU versions advertise a touch-contact button on the multitouch device; Pocket Twin now sends contact-down and contact-up alongside tracking IDs so Android does not interpret them as hover-only events. Selecting the mouse no longer steals that button from the touchscreen.

* Tap, hold, swipe, drag and pinch directly on the guest's visible image. Up to ten simultaneous contacts are tracked independently; S Pen tip input is a finger contact, without pressure or tilt. The fit rectangle matches both renderers and ignores the surrounding black bars. If the touchscreen is unavailable, the viewer uses a single-pointer USB tablet; use **Menu → Use mouse** to select it explicitly. Bluetooth/USB mouse hover, buttons and vertical wheel use the mouse path.
* The fixed bottom bar has guest **Back**, **Home**, **Switch** (Alt+Tab), **Keyboard**, and **Menu**. Use **Leave** in the header to exit the viewer while keeping the VM running. The header indicates Touch or Mouse and the renderer in use. Tap the status for network details.
* **Keyboard** opens the host input method and two independently horizontally scrollable rows just above it. The first row contains common editing keys, sticky one-shot Ctrl/Alt/Shift/Meta, lock keys and system controls; the second has arrow icons, Home/End, Page Up/Down, all F1–F12 keys and the numeric keypad. Paste and Hide stay accessible above the rows. Committed ASCII and hardware keys use an acknowledged input channel with distinct press/release reports. An unfinished composition remains local. Paste accepts up to 4096 ASCII characters including newline and tab; large pastes are paced to avoid overwhelming the emulated keyboard. Use the guest's keyboard for other scripts. For firmware or a guest without a VirtIO keyboard driver, choose **Menu → Use compatibility keyboard (USB/PS2)**.
* **Menu** contains secondary keys, rendering, phone/SMS drafts, network and a hide-system-bars option. The guest's own navigation bar and gestures remain available. Closing or resizing the viewer clears active touch contacts. Move floods are coalesced while press/release order is preserved.

The authenticated input connection sends contact snapshots, tablet events, navigation and bounded keyboard batches to QEMU via QMP. Disconnecting releases pressed keys, mouse buttons and active contacts. A monitor acknowledgment alone is not proof that Android handled an event; the CI guest test reads real Linux evdev events to verify delivery to the intended virtual device. No raw Galaxy input devices are exposed.

### Android-specific input (recommended for LineageOS)

Install `android-tools` in Termux and completely stop the old guest. Choose **Android controls / USB fallback** in the ARM64 input selector. The runtime uses the image's ADB-over-Ethernet endpoint through a private filesystem Unix socket and a separate local ADB server. No TCP ADB port is published, including in offline mode. Android's normal ADB authorization is unchanged; if the guest prompts for authorization, accept it inside Android. If the guest doesn't start ADB or QEMU lacks Unix forwarding, the runtime stays on the upstream-style USB tablet, keyboard and mouse. Native VirtIO multitouch is still selectable for experimentation.

The Android route injects completed single-finger taps, swipes, long presses, mouse clicks, navigation buttons and keyboard combinations through the guest's Android input service. Single-finger gestures are sent on release; live multi-touch is not supported by this route. **Guest controls → Boot and input diagnostics** displays host presses, runtime button transitions and completed/failed ADB commands so it is possible to distinguish a host routing issue from a guest-side issue. ADB authorization and actual app behavior depend on the guest image; Linux evdev testing alone does not establish that Android responds.

### Performance on an ARM64 phone

The first launch after this update defaults to Balanced (720×1280, 4 vCPUs). Fast requests 640×1136 with 4 vCPUs, Battery uses 640×1136 with 2, and Parallel requests 720×1280 with up to 6. CPU counts are capped by the host affinity mask. Ultra boots with a 720×1280 virtual panel and 4 vCPUs. Once the private Android controls connection is ready, Ultra requests 220 dpi followed by a 480×854 logical display and disables system animations. Other profiles restore saved overrides when connected through Android controls. The actual speed depends on the workload.

Software ARM64 emulation uses Cortex-A76 to avoid an [EDK2 firmware stall on some QEMU CPU configurations](https://github.com/tianocore/edk2/issues/11962). The TCG translation cache is 384 MiB. Fast, Parallel and Ultra can use 512 MiB when host memory permits.

With the hardware virtualization checkbox enabled, Pocket Twin attempts a no-disk KVM startup probe only when Termux can access /dev/kvm. If the probe fails, or KVM is disabled, it uses multithreaded TCG. Most stock unrooted Android phones do not grant ordinary Termux apps KVM access, and the QEMU binary must also support it. Tap the viewer status to see the chosen accelerator, vCPU count and requested resolution. No rooting, bootloader changes or security bypasses are attempted.

ARM64 disk operations use a dedicated QEMU I/O thread with normal writeback caching and threaded AIO. The viewer avoids presenting empty RFB updates, limits frame requests to 30 FPS by default and offers a 60 FPS limit in the menu. The limit affects display work, not input transmission or guest CPU speed. Hardware Vulkan presentation remains distinct from guest 3D acceleration: the guest still uses software graphics, and its first boot and app compilation can take minutes. Pocket Twin does not claim Adreno/NPU passthrough or a particular speedup.

### What to expect during startup

The importer selects **Advanced options → Mesa swrast graphics**, enables LineageOS’s low performance optimization and switches off the boot animation on a fresh copy. It checks the original ZIP, the original disks and the exact 1 KiB GRUB settings block before writing the settings. It never changes the downloaded ZIP or edits GRUB settings on an existing installation. The guest’s own boot menu provides the settings.

The first start on this version uses `qemu-img` and `qemu-io` to create a separate persistent copy-on-write disk, `vda-display.qcow2`. It uses `vda.qcow2` as a relative backing file. The graphics change writes one 512-byte sector on the new layer. Pocket Twin matches the exact SHA-256 of the pinned image’s system property header and verifies the result before activating the layer. This keeps the original disk intact. QEMU continues to write user data to `vdb.qcow2`. Keep all three files together. Subsequent system writes go to the overlay, so deleting it can lose state.

SurfaceFlinger compiles shaders on demand. At 720 × 1280, 320 dpi gives Android a phone-sized 360 × 640 dp display. The guest keeps its long emulation timeouts with normal windowing support. This avoids the System UI failure when desktop mode requests freeform windows under the low-RAM profile.

Allow the boot menu to count down. A dark screen can last several minutes while Android prepares apps. The indicator shows boot stages inferred from the serial console. Tapping a visible frame hides the indicator until the stage changes. Progress checks continue in the background while the viewer is open. The runtime writes stage names and elapsed times to `~/.pocket-twin/latest.log` and discards raw serial output. A repeating restart or a stalled screen can indicate that Android failed to finish booting. A network label or a successful console test alone cannot establish a working Android session.

## Mobile data, calls and texts

* Use **Galaxy SIM options → Open SIM settings** to choose your active data SIM on the Galaxy. Turn **Share internet on next boot** on before starting the VM. QEMU provides Ethernet through user-mode NAT for outbound TCP, UDP and DNS. The phone's selected route applies, including Wi-Fi, mobile data costs and any applicable VPN policy. The console label reports the VM's configuration. Check a website in the guest to test connectivity. There is no inbound port forwarding, carrier radio, dedicated mobile IP or direct access to SIM authentication. Networking is off by default.
* To prepare a call or text, open the browser in a trusted, network-enabled guest and focus an empty address bar. Press **Phone → Type link** on the viewer toolbar, verify the URL begins with `http://10.0.2.2:`, then press **Enter**. A local form asks for a number and optional message. Only enter information you trust the guest to handle. The address uses QEMU's host loopback alias. VPN rules and browsers that block local HTTP can prevent it from loading.
* Review the draft on the Galaxy. Open Phone or Messages, check the recipient, choose the active line there if offered, then explicitly call or send. The host app handles call audio, billing and incoming replies. The guest has no automatic access to calls, SMS, MMS, RCS, authentication codes or incoming audio. The app requests no call, SMS, contacts or microphone permissions. Use the physical phone directly for emergency calls.
* The form listens on loopback at a random port for one request. The URL contains a random 128-bit token. The server stops after a valid submission, after three minutes, when the viewer pauses or when cancelled via **Phone**. Browser history can contain the expired URL. No request content is logged by Pocket Twin. The local connection is unencrypted. Do not enable it for an untrusted guest.

## Android-x86 alternative

This runs on the **personal** side. Android-x86 images can be old, unsupported or incompatible with ARM-only apps. Use a trusted image and check its checksum. Keep the VM offline for experimentation. Avoid sensitive logins. Software x86 emulation on ARM can be very slow and can drain the battery.

1. Install and initialize [Termux](https://github.com/termux/termux-app#installation) from its official F-Droid or GitHub distribution. Keep related add-ons from the same source. In Termux run the following.

   ```sh
   pkg update
   pkg install python qemu-system-x86-64-headless
   mkdir -p ~/.pocket-twin ~/.termux
   termux-setup-storage
   ```

2. Obtain a trusted, BIOS-bootable [Android-x86 ISO](https://www.android-x86.org/releases) for x86-64. Save it as `android.iso` in Downloads and copy it into Termux. The app never needs broad storage access.

   ```sh
   cp ~/storage/downloads/android.iso ~/.pocket-twin/android.iso
   ```

3. Set one line in `~/.termux/termux.properties` to `allow-external-apps = true` and run `termux-reload-settings`. Open **Pocket Twin → Virtual machine → Grant Termux access**. Android may require granting the permission in App info. The [Termux command permission](https://github.com/termux/termux-app/wiki/RUN_COMMAND-Intent) gives its holders access to run arbitrary commands as your Termux user. Only grant it to trusted apps. You can revoke it and switch off external commands when finished.

4. Choose 2 GiB of RAM initially. Leave internet sharing off. Select **Start from installer ISO**. The first start creates a sparse 16 GiB image in Termux private storage. Reserve enough free space for its growth. **Leave** closes only the console. **Reconnect to display** returns to it. Rotate the phone for a wider view. Use the bottom row of keys to navigate text menus. Swipe that row for more keys. **Type** sends printable US ASCII. Touch acts as a single pointer.

5. Try the live option first. For a persistent installation use the [Android-x86 installer](https://www.android-x86.org/installhowto.html). On the blank 16 GiB virtual IDE disk, use an MBR partition table and one bootable primary partition. Format the guest partition as ext4 and install GRUB for BIOS. Only format a new or intentionally disposable guest disk. Reboot into the installed system or shut down and select **Boot installed system**. The launcher attaches no host disk. If the guest display stays black try a VESA or safe graphics boot entry, or a compatible guest image.

6. Use the guest’s own shutdown UI. **Send power button** sends an ACPI power event that some guests ignore. **Force stop guest** cuts virtual power and can corrupt the disk. Stop the guest before copying `~/.pocket-twin/android.img` and `machine.uuid` as a backup. Uninstalling Termux or clearing its storage deletes the virtual disk. If the controller is removed while QEMU runs, shut down the guest from Termux before reinstalling.

The guest can remain active after switching to other apps as long as Android keeps Termux and its child processes alive. Termux’s wake lock can help during an attended session. It does not prevent Android or Samsung from killing processes. Check the Termux notification and `~/.pocket-twin/latest.log` if no display appears.

## Trust and implementation

* The APK uses Android’s native profile APIs, with no analytics or remote control service. The app shows only a short suffix of its profile-specific Android ID. The UI does not accept remote commands.
* The VM runner is in `app/src/main/assets/vm.py`. A file lock prevents two runners from writing the disk at once. One persistent machine UUID supplies a stable virtual NIC address. Networking defaults to off. Enabling it uses QEMU user networking with no inbound port forwarding. Guests can reach network resources available to the host, including local addresses and metered mobile data.
* The runtime listens on IPv4 loopback. The app and runtime authenticate with fresh nonces and HMAC-SHA-256. After authentication, the runtime relays the display through a private Unix socket inside Termux. Hosts that cannot bind a Unix socket use an anonymous socket pair through QMP. Neither path exposes a TCP VNC port. The loopback pixel and input stream is unencrypted. Treat the OS, Termux and software with access to them as trusted. Do not use a hostile image. QEMU shares the Termux security boundary.
* A private one-time Termux result callback lets the app show a startup error even if the viewer was closed. The app saves only the latest launch identifier and a short error in private preferences. Starting again clears the error. The runtime discards guest serial output.
* The app does not guarantee Play certification, separate phone services, uninterrupted execution, per-app routing, full device virtualization or successful provisioning on a specific One UI build.

## Build and publish

On Linux, install JDK 21, Python 3, the Android command-line tools and the following SDK components. Set `ANDROID_HOME` and put the JDK tools on PATH.

```sh
sdkmanager "platforms;android-36" "build-tools;36.0.0" "ndk;28.2.13676358"
bash tools/build.sh
```

The script uses NDK Clang, AAPT2, javac, D8, zipalign and apksigner. It packages uncompressed, 16 KiB aligned Vulkan libraries for arm64-v8a, armeabi-v7a, x86 and x86_64. It writes both variants and SHA-256 files to `out/`. Use `bash tools/build.sh debug` or `bash tools/build.sh release` to select one. `VERSION_CODE` defaults to 1. For local signed production builds set `POCKET_KEYSTORE` to a PKCS12 file with alias `pockettwin` and export `POCKET_KEY_PASSWORD` with the matching store and key password. Keep both outside the repository.

To create the intended **public** repository from the extracted source directory, use an authenticated GitHub CLI with organization repository creation, workflow push and Actions secret permissions. The signing option requires OpenSSL and keytool. Review the scripts first.

```sh
bash tools/publish.sh --sign
```

This creates `gptenv/pocket-twin`, configures the signing secrets and pushes `main` without force. If the repo already exists, use its normal Git workflow. Run `bash tools/configure-signing.sh` independently to configure an existing repository. The key and password are stored privately under `$XDG_CONFIG_HOME/pocket-twin/signing`, defaulting to `~/.config/pocket-twin/signing`. Back them up securely. Protect write access to the repository and review workflow changes. A maintainer who can change the signing job could obtain the key.

Every push or merge into `main` triggers **Android APKs**. New runs cancel older runs of the same workflow on that branch. It publishes two separate Actions artifacts containing the APK and SHA-256 for 30 days. The release job reads `POCKET_KEYSTORE_B64` and `POCKET_KEY_PASSWORD` on main. With neither it publishes an explicitly unsigned release. With just one it fails. The debug key is transient on a clean runner. The APKs are in **Actions → run → Artifacts**. They are not committed to source control.

The console job runs `python3 tools/ci/console.py` with both QEMU architectures, UEFI, qemu-img, qemu-io and the Android SDK. It also runs a headless Vulkan swapchain test with Mesa and checks five frames of different sizes and orientations. It checks bad ZIP and busy port errors, leaving and reconnecting during a nine-second monitor delay, guest identities, configured network modes and local phone draft handling using sparse test disks with a single fixture sector, a host-only bitmap stand-in and sample data. The input checks exercise aspect-fit coordinate mapping, press/release ordering under a burst of movements, QMP two-finger contact updates when supported, mouse buttons/wheel, navigation commands and reconnection. It checks that the original disk remains unchanged and the display layer survives a restart. A separate CI job boots a small, disposable Linux guest from a kernel and custom initramfs, reads the actual evdev device events, and tests touch-contact buttons when advertised, mouse press/release, real keyboard keys and compatibility routing including cleanup after disconnect. These tests do not boot the full Android distribution or validate an on-device input method, connect to a carrier, activate an eSIM or make calls.

The **Boot ARM64 Android through the viewer** workflow checks the pinned LineageOS image with recovery and Ultra settings on changes to the runtime or viewer protocol. It waits for Android boot completion, checks for a sustained visible interface and saves a PNG from each disposable test guest. **Real LineageOS input integration** separately tests a Settings tap through Android controls.

For a local test of the real import, set `POCKET_TWIN_ARM_ZIP` to the downloaded file's path and run `python3 tools/ci/console.py` with a few GiB free in the temporary directory. This uses disposable disks, checks the imported files with `qemu-img check` and relaunches without the ZIP. The standard Actions run does not download this third-party image.

For a longer local regression test, also set `POCKET_TWIN_BOOT_TEST=1`. This boots the 3 GiB ARM64 guest with user-mode networking, waits up to 20 minutes for Android’s boot-complete signal and checks actual viewer pixels. Set `POCKET_TWIN_SCREENSHOT` to a new PNG path to inspect the frame. A pass establishes that a nonblank image reached the Java console after Android boot. Verify the launcher and input separately. The host-side checks cannot validate the graphics driver on a particular phone.

### Platform references

* [Work profiles](https://developer.android.com/work/managed-profiles) and [device policy controller setup](https://developer.android.com/work/dpc/build-dpc)
* [Android ID](https://developer.android.com/reference/android/provider/Settings.Secure#ANDROID_ID) and [multi-profile eUICC hardware](https://source.android.com/docs/core/connect/esim-mep)
* [EuiccManager](https://developer.android.com/reference/android/telephony/euicc/EuiccManager) and [managed subscription IDs](https://developer.android.com/reference/android/app/admin/DevicePolicyManager#getSubscriptionIds())
* [QEMU system emulation](https://www.qemu.org/docs/master/system/qemu-manpage.html) and [QMP](https://www.qemu.org/docs/master/interop/qemu-qmp-ref.html)

## License

[MIT](LICENSE) covers Pocket Twin source. Termux, QEMU, Android and guest images are acquired separately under their respective licenses.
