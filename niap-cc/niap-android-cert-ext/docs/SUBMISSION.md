# Updating the submission copy in `security-certification-resources`

This repository (`github.com/KVVat/niap-android-cert-ext`) is the **source of truth** for the app-level library track.
The copy under `security-certification-resources/niap-cc/niap-android-cert-ext` is generated from it. Do not edit that copy by hand; regenerate it with the steps below.

## Reference to use

| Item | Value |
|---|---|
| Branch | `fix/tls-lab-findings` |
| Release tag | `resubmission-2026-12-04` (also recorded as `Git Commit` in `MANIFEST.txt`) |
| Previous submission (2026-11-19) | branch `submission/2026-11-19` (exact snapshot of the earlier package) |

## 1. Build the package (in this repository)

```bash
git checkout resubmission-2026-12-04   # or the branch head for a newer drop
./tools/package-submission.sh dist/<yyyyMMdd>
```

- The script requires a clean git tree. It runs the hidden-API static check, Android Lint and the cert-lib unit tests, then builds everything with `-PskipTestbedCopy=true`.
- Output (in `dist/<yyyyMMdd>/`):
  - `niap-android-cert-ext.zip`: the app-level source tree (this is what goes into `niap-cc/`)
  - `niap-cert-lib-release.zip`: library sources, tests and the release AAR
  - `cert-lib-release.aar`, `validator-test-app-strict-debug.apk`, `validator-test-app-relaxed-debug.apk`, `cert-manager-debug.apk`, `cert-test-app-debug.apk`
  - `SHA256SUMS` and `MANIFEST.txt` (commit, branch, tool versions, file list)
- **Do not run the script inside `security-certification-resources`.** There the folder is not part of this git repository, so the clean-tree check and the `git ls-files`-based file selection do not work.

## 2. Update `niap-cc/niap-android-cert-ext`

```bash
SCR=~/AndroidStudioProjects/security-certification-resources
PKG=<path-to-this-repo>/dist/<yyyyMMdd>

rm -rf "$SCR/niap-cc/niap-android-cert-ext"           # the previous drop is preserved in branch submission/2026-11-19
unzip -q "$PKG/niap-android-cert-ext.zip" -d "$SCR/niap-cc/"   # creates niap-cc/niap-android-cert-ext/
mkdir -p "$SCR/niap-cc/niap-android-cert-ext/build/distributions"
cp "$PKG"/*.zip "$PKG/SHA256SUMS" "$PKG/MANIFEST.txt" "$SCR/niap-cc/niap-android-cert-ext/build/distributions/"
```

Hand the APKs and the AAR from `$PKG` to the evaluation lab as separate deliverables. The `build/` folder is only a local artifact location, and the copied `.gitignore` excludes it from git.

## 3. Verify the copy builds in place

```bash
cd "$SCR/niap-cc/niap-android-cert-ext"
./gradlew --console=plain -PskipTestbedCopy=true \
  :cert-lib:testDebugUnitTest :cert-lib:assembleRelease :validator-test-app:assembleStrictDebug
```

`settings.gradle.kts` finds `testbed-core` and `testbedui-plugins` automatically: it checks one level up (standalone checkout) and then three levels up (this layout). You can also pass `-PtestbedRoot=<dir>`. Always pass `-PskipTestbedCopy=true` so that no APKs are copied into the test runner's resources.

## 4. Commit in `security-certification-resources`

- Commit only the source tree, i.e. what `niap-android-cert-ext.zip` contains. Do not commit `build/`, `dist/` or generated outputs.
- In the commit / pull request message, record the source tag or commit and the `SHA256SUMS` of the delivered artifacts.
- The OS-level PoC (`poc_patch_for_26q2`, `cert-manager-system`, `cert-testapp-system`, `strict-browser-app`, `poc-design`) is intentionally not part of the submission copy.
