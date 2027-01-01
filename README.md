# Ncell Auto

[Download the latest signed APK](https://github.com/anishkn04/ncell-auto/releases/latest) · [Setup and build guide](AUTO-CLAIMS.md)

This personal fork of [Ncell Lite](https://github.com/rohityadav-sas/ncell-lite) adds optional daily 100 MB and free Shake & Win claims to Home. It requires Android 8 or newer and uses AndroidX WorkManager for background checks. Android may delay checks when the device is offline or asleep.

Install the APK from Releases to receive updates signed with the same key. Ncell Auto installs alongside Ncell Lite. Signing in may end your previous Ncell session. Preview both offers on Home before enabling automation.

Ncell Auto is an unofficial community project independent of Ncell. Offer availability and eligibility depend on Ncell.

## Privacy and permissions

The app uses Android Keystore to protect login tokens and disables Android backup. It does not request SMS access.

| Permission | Purpose |
| --- | --- |
| Internet | Contact Ncell and load online services. |
| Notifications | Show automatic claim results if allowed. |
| Camera | Scan a scratch-card PIN when using Recharge. |

## Build from Source

No Android Studio required — build from the command line on **Linux** or **Windows (PowerShell)**:

### 1. Set up JDK & Android SDK (first time only)
```bash
# Linux
./scripts/setup-environment.sh

# Windows (PowerShell)
.\scripts\setup-environment.ps1
```

### 2. Build a Debug APK
```bash
# Linux
./scripts/apk.sh

# Windows (PowerShell)
.\scripts\apk.ps1
```

### 3. Build a Signed Release APK
```bash
# Generate your own local keystore once (git-ignored)
./scripts/setup-keys.sh        # or .\scripts\setup-keys.ps1

# Build signed release APK
./scripts/apk.sh --release     # or .\scripts\apk.ps1 -Release
```

The signed APK is output to `app/build/outputs/apk/release/app-release.apk`.

---

## License

Released under the [MIT License](LICENSE).
