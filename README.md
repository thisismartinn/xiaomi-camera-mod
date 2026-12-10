# Xiaomi Camera Mod

Two LSPosed/Vector modules (libxposed API 101-102) for the Xiaomi Camera on HyperOS. Each does one job, installs on its own and has its own package, so you can use either or both.

| Module | What it does | Package |
| ------ | ------------ | ------- |
| [HyperFilmFilters](app/README.md) | Brings all twelve film filters (600F, BF70, R600, P100F, F-50, KC64, V250, H400, KP160, FC400, C-50D, KG200) back to the filter panel and the filter strip, in the standard UI and the Leica UI. | `io.martin.hyperfilters` |
| [HyperCameraMod](cameramod/README.md) | Turns on features the camera already contains: the Palette and Parameters panel, the Original colour style, Leica Essential mode in the standard UI, Portrait Mode EV adjustment (including Camera Ring support), and the optional Leica Essential CMOS style. | `io.martin.hypercameramod` |

Both are developed and tested on the Xiaomi 17 Ultra (Leica edition) with Xiaomi Camera 6.7 on HyperOS 4. They do not check the camera's version number: they look for what they need and, when it is not there, leave the camera unchanged and say so. Each module's README lists what it looks for.

## Camera builds

The camera is obfuscated, so class and method names change between builds. Each module carries a layout ("profile") per camera build it knows and uses the first that fits.

| Camera build | HyperOS | HyperFilmFilters | HyperCameraMod |
| ------------ | ------- | ---------------- | -------------- |
| 6.7.000280.0 | 4.0.5.0 | Tested | Tested |
| 6.7.000500.0 | 4.0.x | Supported | Tested |
| 6.7.000710.0 | 4.0.9.0 (OS4.0.9.0.XPACNXM) | Layout added from the decompiled build, 2.0.1 | Layout added from the decompiled build, 1.0.14 |
| 6.8.002230.0 | 4.0 (Xiaomi 18 Pro) | Layout added from the static code | Portrait EV only |

"Layout added" means the names were found by comparing the decompiled camera with the previous build; it has been compiled but still needs a run on a phone. If a build is not known, the module leaves the camera unchanged and shows a toast once per camera version.

## Use

1. Install the module you want and enable it in LSPosed or Vector. Set its scope to **Camera** only.
2. Force-stop Camera and open it again.

If the camera misbehaves, disable the module and force-stop Camera to restore the stock behaviour. Nothing on the system partition is changed.

## Build

A Gradle project with two modules. It needs the Android SDK (compileSdk 37, build-tools 37.0.0); put `sdk.dir=...` in `local.properties`, then:

```bash
./gradlew assembleRelease
```

or `:app:assembleRelease` / `:cameramod:assembleRelease` for one module. A local build is signed with the debug key. The release builds made by the GitHub workflow (`.github/workflows/build-modules.yml`) are signed with the release keystore stored in the repository's secrets (`KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`); the same key signs HyperPaletteMod. Android will not update an app with a different signature, so switching between a debug-signed and a release-signed build means uninstalling first (the module's settings are lost).

## Disclaimer

Unofficial community modules, not affiliated with Xiaomi. They hook internal camera code and are provided as is, for personal use. Use them at your own risk.
