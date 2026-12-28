# Releasing EasyTouch Open

Releases are automated via [`.github/workflows/release.yml`](../.github/workflows/release.yml) whenever a SemVer tag `vX.Y.Z` is pushed to `main` (or triggered manually via `workflow_dispatch`).

## Release Checklist

1. Bump the version in both Gradle manifests so they match the tag:
   - `app/build.gradle.kts` (`versionCode` + `versionName = "X.Y.Z"`)
   - `desktop/build.gradle.kts` (`packageVersion = "X.Y.Z"`)
2. Add a matching `## [X.Y.Z] - YYYY-MM-DD` section to `CHANGELOG.md`.
3. Verify tests locally:
   ```bash
   ./gradlew :shared:test :app:testDebugUnitTest :desktop:compileKotlin
   ```
4. Commit, push `main`, and push the annotated tag:
   ```bash
   git tag -a vX.Y.Z -m "Release vX.Y.Z"
   git push origin main vX.Y.Z
   ```

## Signing Infrastructure

All signing secrets and OIDC bindings live exclusively in the GitHub **`release`** environment — zero signing keys are stored in the repository.

### Windows Authenticode (Azure Artifact Signing via OIDC)
- `sign-windows` authenticates to Azure using Entra ID OIDC federated credentials scoped strictly to `repo:suburbazine/easytouch-open:environment:release`.
- Both `EasyTouchOpen.exe` (inside the portable ZIP) and the Velopack installer `EasyTouchOpen-vX.Y.Z-windows-x64-Setup.exe` are SHA-256 signed and RFC 3161 timestamped (`http://timestamp.acs.microsoft.com`) under **Xtremission LLC**.
- Verify on Windows PowerShell:
  ```powershell
  Get-AuthenticodeSignature .\EasyTouchOpen-vX.Y.Z-windows-x64-Setup.exe |
    Format-List Status, SignerCertificate, TimeStamperCertificate
  ```

### Android Release Signing
- `build-sign-android` decodes `secrets.ANDROID_KEYSTORE_B64` into `$RUNNER_TEMP`, verifies its SHA-256 certificate fingerprint against `vars.ANDROID_SIGNING_CERT_SHA256`, builds `:app:assembleRelease` and `:app:bundleRelease` with `EASYTOUCH_REQUIRE_RELEASE_SIGNING=true`, and verifies the resulting APK with `apksigner`.
- Verify locally:
  ```bash
  apksigner verify --verbose --print-certs EasyTouchOpen-vX.Y.Z-android-release.apk
  ```

### macOS & Linux
- **macOS (`arm64`):** Built on Apple Silicon (`macos-latest`), ad-hoc signed with `codesign --force --deep --sign -`, packaged as `.dmg` and `.zip`.
- **Linux (`x64`):** Built on `ubuntu-latest`, packaged as `.deb` and `.tar.gz`.

### Checksums
Every release includes `SHA256SUMS.txt`:
```bash
sha256sum -c SHA256SUMS.txt --ignore-missing
```
