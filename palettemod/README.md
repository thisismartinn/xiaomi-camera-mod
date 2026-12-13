# HyperPaletteMod

An LSPosed/Vector module (libxposed API 101-102) for the **Palette** feature across two Xiaomi apps, with a settings screen of its own. Package: `io.martin.hyperpalettemod`. It installs alongside HyperCameraMod and HyperFilmFilters.

Developed and tested on the Xiaomi 17 Ultra (Leica edition) with Xiaomi Camera `6.7.000500.0` and `6.7.000710` (0.4.10+, HyperOS 4.0.9.0), and Media Editor `2.10.40.7` / `2.10.43.0.6`, Media Editor `2.10.43.3.4` on HyperOS 4.0.9.0 (the Edit button on the selected filter works since 0.4.6). Since 0.4.7, portrait photos keep their depth data (portrait XMP, Xiaomi APP3/APP4 segments, raw + depth trailer) so Blur can still be edited after saving with Palette (JPEG only).

## Scope

Enable it for **Camera** (`com.android.camera`) and **Media Editor** (`com.miui.mediaeditor`). The settings screen shows whether both are in the scope and has a button to request them.

## Settings (open the module's app)

| Setting | Default | What it does |
| ------- | ------- | ------------ |
| Enable Palette pad | on | The Media Editor opens its Saturation / Tone pad only when `Build.DEVICE` is in a built-in list (`madrid`, `venice`, `hongkong`, the 18 series). The module adds this phone to that list. Read when the editor starts. |
| Single-line pad values | on | The pad's number fields are a fixed 16 dp wide, which wraps two-digit values in this phone's font. They are widened to fit `100` on one line. |
| Compare against saved look | off | Makes the Media Editor's Compare (before/after) button show the photo's initial saved Palette look instead of the unfiltered original. |
| Non-destructive Palette re-edit | on | Stops the camera's HAL from baking the filter in (the module hooks the request builder `n9.z0` / `n9.v0` `L1`), so the module receives the unfiltered source frame and the live filter + Palette values and renders the filter itself. Off = stock camera behaviour and regular file size. Force-stop Camera after changing. |
| Photo re-edit data | Filtered photos | Controls which saved HEIC and JPEG photos get re-edit metadata (`edit` item / trailing protobuf + `micamedit` XMP): **Off**, **Filtered photos**, or **Every photo**. Read on every save. |
| Fallback filter ID | `58` | Editor filter ID used only if the camera's filter ID cannot be mapped automatically. |
| Force-stop Camera & Media Editor | — | Convenience button in the settings screen to restart both apps after changing settings. |

Settings are stored in the framework's remote preferences (`io.github.libxposed.service`), so changes reach the hooked apps without restarting the module app. Without framework support the defaults apply.

## How it works

### Media Editor (`com.miui.mediaeditor`)
- Adds the current `Build.DEVICE` to the editor's Palette allow-list so the Saturation / Tone pad opens for photos with re-edit data.
- On Leica Edition (`nezha` + `ro.theme_customize`) Xiaomi's `tt.a.g()` hides the filter **Edit (Palette) button** even though `nezha` is in the list. The module makes `tt.a.g()` answer false only inside the Palette gate (`yi.p.a(..) && !tt.a.g()`), and also hooks and deoptimizes the gate's callers (`e00.g.s`, `f00.t.s`, `i00.b.d0`) so ART cannot inline the check past the hook (0.4.6).
- Hooks `LayoutInflater.inflate` to widen the Palette pad's numeric labels so two-digit values stay on one line.

### Camera (`com.android.camera`)
- **Non-destructive Palette re-edit (default ON):**
  - Captures the unfiltered HEIC or JPEG frame and the camera's live `MIVIRenderTag` `@StyleAdjustEffect` filter/Palette parameters (mapping 17 Ultra filter IDs to Media Editor filter IDs dynamically).
  - Renders the filtered outer image on-device via the camera's own `CandySDK` (RGBA Bitmap mode), encoding HEIC with Jetpack `HeifWriter` (quality 98) and JPEG with `Bitmap.compress` (quality 98).
  - **HEIC:** Copies the original EXIF and Display P3 / ICC `colr` profile onto the rendered HEIC, strips any stale unfiltered `XMTH` quick-view JPEG, replaces the EXIF IFD1 thumbnail in-place with a filtered 240 px JPEG, and embeds the unfiltered HEIC + live filter/Palette record inside the `edit` protobuf (`micamedit` XMP + `iref cdsc` references).
  - **JPEG:** Preserves the original EXIF, Display P3 `ICC_PROFILE`, and Ultra HDR `Gainmap` (`MPF` + `Container:Directory` XMP + secondary gainmap image) on the rendered JPEG, replaces the EXIF IFD1 thumbnail with a filtered 240 px JPEG, adds the `micamedit` APP1 XMP (`http://ns.xiaomi.com/photos/1.0/camera/reedit` with `version`, `offset`, `len`), and appends the `ReEditDataBeanMsg` protobuf (containing the unfiltered JPEG + live filter/Palette record) directly after the final `FF D9` EOI marker.
  - Gallery displays the filtered photo, while Media Editor opens the Palette pad with the exact filter and Palette values for non-destructive re-editing.
  - Hooks the camera's save writers (6.7.000500 / 6.7.000710 names: `v7.j.b` / `Hw.o` `TaskDataStorageWriter`, `n7.M` / `n7.K` Storage `J` / `x` / `B`, `n7.f.c`, `W8.e.e`) so the filtered re-editable photo is written immediately on save, with a `DCIM/Camera` `FileObserver` fallback (2500 ms delay). The fallback skips the camera's 16 MiB placeholder and waits for a stable file; after a write-back the MediaStore entry is refreshed so Gallery does not keep the old picture.
  - **Instant filtered thumbnail and preview (0.4.13–0.4.22):** the viewfinder thumbnail (`A4.v1.v0` / `A4.q1.v0`) is filtered in place; the quick image Camera writes right after the shutter (`v7.g` saveToHeic → `Im.d.e(Bitmap)`) is filtered on its way into the HEIC encoder together with the Exif thumbnail embedded in it (`Im.i.a`); the separate quick-view JPEG for Gallery (`Storage.B`) is filtered too, at 1600 px since the real photo replaces it within a second or two. Per shot this adds about 130 ms of background work (quick-view ~65 ms, quick image ~50 ms, Exif thumbnail ~10 ms) and ~10 ms on the UI thread for the viewfinder thumbnail. Without these, Camera and Gallery show an unfiltered image for the first second after the shot.
  - **Portrait JPEG:** depth data (portrait XMP, Xiaomi APP3/APP4, raw + depth trailer) is preserved and the raw image in the trailer is filtered so Blur keeps the look.
- **Neutral fallback (when Non-destructive Palette re-edit is OFF):**
  - Embeds the saved photo itself as the source with a neutral operation (0 % filter, 0 Palette values) so the editor's Palette pad still opens and adjusts on top of the photo.
- **Safety checks:** Every modified HEIC and JPEG is read back and verified before writing; photos that already contain re-edit data are skipped.

## Known limitations

**Compatibility**

- Camera hooks are matched to the 6.7.000500 and 6.7.000710 layouts (`n7.M`/`n7.K`, `v7.j`/`Hw.o`, `A4.v1`/`A4.q1`, `n9.z0`/`n9.v0`). Camera 6.8 and other builds are untested. The names are obfuscated, so a new Camera build can break individual hooks until its names are added.
- Tested only on the Xiaomi 17 Ultra (`nezha`) on HyperOS 4.0.9.0. Other devices and HyperOS versions are unverified, especially where the HAL's own filter bake differs (the module skips the request builder's `L1` step).

**Features**

- Re-editing the Palette on portrait photos is not supported. Portrait filtering and Blur depth data work.
- The quick view and Exif thumbnail use the style recorded in the last 3 seconds. If the module has no recent style, they stay unfiltered and a brief unfiltered flash can show.
- The quick-view image is capped at 1600 px on its long edge and saved as JPEG quality 92, for speed (about 66 ms). The full photo replaces it about 1 to 1.6 s later, up to 4.6 s on the telephoto.
- The Exif thumbnail is re-encoded to fit the placeholder's original size (quality drops from 92 towards 40 if needed) and zero-padded. This depends on the 16 MiB placeholder layout.

**Design trade-offs**

- The module renders the filter itself through the camera's CandySDK instead of the HAL. That costs about 240 to 270 ms for the full photo, plus about 130 ms in the background and about 10 ms on the UI thread for the quick image, on every shot.
- It relies on camera internals: CandySDK, the HEIC encoder and the Exif layout of the placeholder. If an update changes any of them, the affected hook logs a failure and stays off; the camera keeps working.

## Use

1. Install the module, enable it in LSPosed or Vector, and set its scope to **Camera** and **Media Editor**.
2. Open **HyperPaletteMod** (it should show *Active*), adjust settings if needed, and tap **Force-stop Camera & Media Editor**.
3. Take a HEIC or JPEG photo with a filter/Palette look and open it in Gallery → Edit: the filter and Palette pad should open with the live values ready for non-destructive re-editing.

## Logs

```bash
su -c "logcat -d | grep HyperPaletteMod"
```

## Build

```bash
./gradlew :palettemod:assembleRelease
```

Needs the Android SDK (`compileSdk 37`, `build-tools 37.0.0`, Java 21). Uses the release keystore when `KEYSTORE_FILE` / `KEYSTORE_PASSWORD` / `KEY_ALIAS` / `KEY_PASSWORD` are set, otherwise falls back to the debug key.
