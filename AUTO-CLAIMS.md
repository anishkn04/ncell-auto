# Ncell Auto

Local Android 8+ fork of Ncell Lite 1.1.3 (ea69e3b5711e865d300b1ae3beaf83aeb07f4c16).
The application ID is dev.anishkn.ncell.auto. The official app and Lite can stay installed.
Signing in with the same number may invalidate the previous login. The fork does not install upstream updates.

## First use

1. Sign in with your own number and OTP on the phone.
2. On Home, tap **Preview free offers**. This reads recent pack history and current offers without subscribing. Verify the 100 MB title, code and time against your last activation.
3. Tap **Daily 100 MB**, review the offer or next check time, then choose **Enable**. Repeat for **Shake & Win**. Each switch starts its own checks and may submit immediately when eligible. Turn a switch off to stop future checks. An in-flight request cannot be recalled.
4. Allow notifications for results. Use the existing pack history screen to check uncertain results.

Only the active number is checked. The daily pack must have an explicit zero price, match the saved identity once established, and be the verified 100 MB product 5021027 in Data or the fallback Best Offers list. Shake requires a qualifying free offer. Paid packs stay manual.

The automation uses Nepal time, a one-minute cooldown margin and a 00:05 reset after a skipped day. Shake waits for the daily pack check when both are due on the same day. Android can delay jobs during sleep or while offline. Force-stopping the app prevents background work until it is reopened. Missing or changed offers are rechecked hourly. Read failures are rechecked after 30 minutes. An attempted subscription reserves that reward before sending, even on timeout. No same-day submission retry.

## Skip a day

Tap **Skip a day** under Daily 100 MB on Home and confirm the date. If automation is off, choose **Enable & skip** to schedule a future start without contacting Ncell. The app skips tomorrow in Nepal and targets 12:05 AM the following day. Today's claim and Shake & Win stay on their usual schedules. **Undo skip** restores the normal schedule. The skip survives a restart and toggling automation off and on.

A manual 100 MB claim through Buy Packs in this app records a timestamp even with auto-claim off. Turning it on respects the cooldown. If the pack disappears, you can still enable checks. The app uses recent history when available, even for claims made elsewhere. If no identity has been saved, the first qualifying offer is saved before submission. The worker must still verify the live offer and zero price before subscribing. Claiming manually during a skipped day starts a new cooldown and pushes back the next check.

## Local build

Use JDK 21 and Android SDK 36. Run `./gradlew :app:testDebugUnitTest :app:assembleDebug` for offline unit tests and the debug APK after dependencies are cached. To produce a signed release, run `./gradlew :app:assembleRelease -x :app:recompressReleaseApk`. Back up the local signing/key.p12 and keystore.properties privately to preserve the ability to install updates. These are excluded from version control and the source archive. A fresh clone can use the upstream scripts/setup-keys.sh with a new key for a separate installation.

Claim policy and response validation live in Offers.kt. AutoApp.kt coordinates the shared session, scheduling, and submissions. ClaimCard.kt renders the Home controls. The original MIT license applies to upstream code.

The carrier may return an empty subscription history even when a previous claim succeeded. On first setup or after a reinstall, check the activation SMS and wait at least 24 hours after yesterday’s successful activation before enabling. This app has no SMS permission. Once enabled, the local timestamp survives process restarts and APK upgrades. If the free product changes code, automatic activation stops until the code is verified and updated in Offers.kt.

## GitHub releases

Use [Releases](https://github.com/anishkn04/ncell-auto/releases) for the signed APK and SHA256SUMS. Download both to the same directory and run `sha256sum -c SHA256SUMS`. The local signing certificate must match the fingerprint in `scripts/sign-release.sh`.

Push the commit to `local/auto-claims` before tagging it. For the next release after auto.4, run these commands from that branch.

```sh
git tag v1.1.3-auto.5
git push origin v1.1.3-auto.5
```

Match the base version in gradle.properties. Increase the auto revision for every release, including after an upstream version change. Android version codes are 10102 plus this revision. A local build defaults to the revision in gradle.properties. Pass `-Pncell.revision=5` to build auto.5 locally.

The Ncell Auto workflow tests, lints and builds debug on pull requests and pushes to the default branch. Release tags starting with v must match the expected format and point to a commit on that branch. Only a valid new tag publishes a release. To test the complete signing path without publishing, use **Actions → Ncell Auto → Run workflow**, select the default branch and enter the next tag. The dry run creates no Git tag or release.

Keep the four NCELL signing secrets in Actions and the original key backed up privately. Signing takes place after Gradle exits. Only the signed APK and checksum are uploaded as assets. Review workflow changes before granting anyone write access to this repository.

## Upstream release sync

The **Upstream release sync** workflow checks Rohit’s latest Ncell Lite release every six hours and can also be run manually from GitHub Actions. When the release commit is not already in Ncell Auto, it builds a branch named `automation/upstream-release-sync`, merges the upstream commit, runs unit tests, lint and a debug build, then opens or updates a pull request against `local/auto-claims`. It does not merge the PR. A merge conflict or failed check leaves the default branch unchanged and reports a failed workflow run.
