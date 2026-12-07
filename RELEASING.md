# Releasing Cassiopeia Watch

1. Write the release notes in `RELEASE_NOTES_NEXT.md` and ensure they are committed on `origin/main`. From a clean checkout, run `./release.sh <major>.<minor>` (for example, `./release.sh 40.10`). The script fetches main, creates `release/v<version>`, updates the `libs/` submodules to the commits main pins, runs `./gradlew test lint`, updates app metadata and the Fastlane changelog (`<versionCode>.txt`), commits, pushes the branch, and opens a PR. `versionCode` is `major*1000+minor` and must increase.
2. Review the release PR, let CI pass, and merge into main.
3. Verify the fetched main tip has the intended `versionName`, then run the exact tag command printed by the script. The tag must be `v<version>` on a commit reachable from main. The script itself never tags or publishes a release.
4. The tag workflow validates the version and ancestry, runs tests and lint, signs the APK, and creates one **draft prerelease**. If an upload key is configured, it also builds the Google Play App Bundle signed with the **upload key** and keeps it as the `play-bundle` workflow artifact (30 days); it is not attached to the release. It fails if a release already exists for the tag, including a draft, so reruns cannot create duplicate candidates. The assets are `cassiopeia-watch-<version>.apk`, its `.sha256` checksum, `signer-sha256.txt`, `NOTICE`, `LICENSE`, and `THIRD_PARTY_NOTICES.md` when present.
5. Download the draft APK, verify its checksum and signer, and test it on devices before publishing. Freeze the approved commit, APK checksum, and signer; changes require repeating the affected checks. Publish the draft after approval.

For Google Play, optionally add secrets `UPLOAD_KEYSTORE_BASE64`, `UPLOAD_KEYSTORE_PASSWORD` and `UPLOAD_KEY_PASSWORD`, plus the variable `UPLOAD_KEY_ALIAS`. The upload key must be a different key from the app signing key: Play re-signs the bundle with the app signing key enrolled in Play App Signing, and the workflow refuses a bundle signed with the app signing key. Without these secrets the bundle step is skipped.

The APK is built without AGP's encrypted dependency-info block (`dependenciesInfo.includeInApk = false`), which F-Droid rejects; the App Bundle keeps it for Play.

Before tagging, configure repository secrets `KEYSTORE_BASE64`, `KEYSTORE_PASSWORD` and `KEY_PASSWORD`, plus repository variables `KEY_ALIAS` (the key alias, which is not secret) and `EXPECTED_SIGNER_SHA256` containing the trusted signing certificate's SHA-256 fingerprint (hex, optionally colon-separated). Keep the key and an encrypted, test-restored backup outside git. If the account plan allows it after publication, create a protected environment named `signing`, move the three signing secrets from repository scope into it, and add `environment: signing` to the `release` job. Creating the environment alone changes nothing.

## Recovering from a failed run

- **`release.sh` stopped partway.** It prints the commands to undo the local branch. Nothing is published by the script, so starting again is always safe.
- **The tag workflow failed before the draft was created.** Fix the cause and re-run the same workflow run. Do not move the tag.
- **The tag workflow failed after the draft was created** (for example an asset upload error). Re-runs refuse to touch an existing release. Inspect the draft; if it is the incomplete, unapproved candidate, delete only that draft (keep the tag) and re-run the same workflow run. Never delete a draft that has been tested and approved, and never delete a published release.
- **The tag points at the wrong commit.** Do not move it. Delete the draft if one exists, delete the tag, prepare the next version, and tag again. The workflow refuses to release a tag that changed while it was running.
- **Exception: a version that was never published.** While nobody outside the maintainers can have seen the tag (for example before the repository was public), an untested or rejected draft may be replaced: delete the draft, delete the tag, tag the corrected main commit with the same version, and test the new draft. This was done for 40.10 before the first public release.
