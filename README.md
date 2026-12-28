# Pocket Twin

An experimental Android app for two separate uses on a stock phone. Pick **Work space** for a second set of apps and accounts. Pick **Virtual machine** for a separate Android-x86 kernel, OS and disk. You can use either feature independently.

| Capability | Android work profile | Local QEMU machine |
| --- | --- | --- |
| Android installation | Shares the Galaxy OS and installed app versions | Boots your own x86-64 ISO with a separate virtual disk |
| Identity | Separate Android user, accounts, app data and Android ID scope | Persistent guest UUID, virtual hardware and guest app data |
| Play Store | Tries to enable the phone’s preinstalled Store and Google services | Depends on the guest image and Google certification |
| Hardware | Android mediates device access through app permissions and policies | Emulated CPU, VGA, keyboard, USB tablet and optional virtual Ethernet |
| Background use | Both spaces run while the work profile is active | Termux hosts QEMU while the viewer is closed |
| Cellular | Optional managed download to the physical phone on Android 15+ | Optional network sharing only. No cellular baseband |

There is **no new IMEI or independent cellular handset** here. IMEI 2 is part of the host’s cellular equipment. A guest UUID cannot register it as another phone. The VM has no SIM slot, eUICC, carrier voice, SMS, MMS, RCS, camera, microphone or audio passthrough. It does not impersonate a Samsung model. Use a separate carrier-approved phone or modem if independent network registration is required.

## Start with the APK

Requires Android 12 or later. Built with Android SDK 36 and Java 21. No root, ADB, Google credentials or Termux are required to open the app. Only the VM needs Termux.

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

## Boot another Android installation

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
* The viewer listens through a local runtime bound to IPv4 loopback. The app and runtime authenticate with fresh nonces and HMAC-SHA-256. QEMU receives an authenticated socket over its private monitor connection. There is no listening VNC port. The loopback pixel and input stream is unencrypted. Treat the OS, Termux and software with access to them as trusted. Do not use a hostile image. QEMU shares the Termux security boundary.
* The app does not guarantee Play certification, separate phone services, uninterrupted execution, per-app routing, full device virtualization or successful provisioning on a specific One UI build.

## Build and publish

On Linux, install JDK 21, Python 3, the Android command-line tools and the following SDK components. Set `ANDROID_HOME` and put the JDK tools on PATH.

```sh
sdkmanager "platforms;android-36" "build-tools;36.0.0"
bash tools/build.sh
```

The script uses AAPT2, javac, D8, zipalign and apksigner. It writes both variants and SHA-256 files to `out/`. Use `bash tools/build.sh debug` or `bash tools/build.sh release` to select one. `VERSION_CODE` defaults to 1. For local signed production builds set `POCKET_KEYSTORE` to a PKCS12 file with alias `pockettwin` and export `POCKET_KEY_PASSWORD` with the matching store and key password. Keep both outside the repository.

To create the intended **public** repository from the extracted source directory, use an authenticated GitHub CLI with organization repository creation, workflow push and Actions secret permissions. The signing option requires OpenSSL and keytool. Review the scripts first.

```sh
bash tools/publish.sh --sign
```

This creates `gptenv/pocket-twin`, configures the signing secrets and pushes `main` without force. If the repo already exists, use its normal Git workflow. Run `bash tools/configure-signing.sh` independently to configure an existing repository. The key and password are stored privately under `$XDG_CONFIG_HOME/pocket-twin/signing`, defaulting to `~/.config/pocket-twin/signing`. Back them up securely. Protect write access to the repository and review workflow changes. A maintainer who can change the signing job could obtain the key.

Every push or merge into `main` triggers **Android APKs**. It publishes two separate Actions artifacts containing the APK and SHA-256 for 30 days. The release job reads `POCKET_KEYSTORE_B64` and `POCKET_KEY_PASSWORD` on main. With neither it publishes an explicitly unsigned release. With just one it fails. The debug key is transient on a clean runner. The APKs are in **Actions → run → Artifacts**. They are not committed to source control.

The third job runs `python3 tools/ci/console.py` with QEMU and the Android SDK. It starts from blank installer media and reboots from the same virtual disk, verifies a stable UUID, connects the production Java protocol client, receives non-black pixels into a host-only bitmap stand-in, reconnects and stops QEMU. It does not provision an Android profile, sign into Google or activate cellular service.

### Platform references

* [Work profiles](https://developer.android.com/work/managed-profiles) and [device policy controller setup](https://developer.android.com/work/dpc/build-dpc)
* [Android ID](https://developer.android.com/reference/android/provider/Settings.Secure#ANDROID_ID) and [multi-profile eUICC hardware](https://source.android.com/docs/core/connect/esim-mep)
* [EuiccManager](https://developer.android.com/reference/android/telephony/euicc/EuiccManager) and [managed subscription IDs](https://developer.android.com/reference/android/app/admin/DevicePolicyManager#getSubscriptionIds())
* [QEMU system emulation](https://www.qemu.org/docs/master/system/qemu-manpage.html) and [QMP](https://www.qemu.org/docs/master/interop/qemu-qmp-ref.html)

## License

[MIT](LICENSE) covers Pocket Twin source. Termux, QEMU, Android and guest images are acquired separately under their respective licenses.
