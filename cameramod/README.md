# HyperCameraMod

An LSPosed/Vector module (libxposed API 101-102) that turns on features the Xiaomi Camera on HyperOS 4 already contains but leaves off for the Xiaomi 17 Ultra. It is separate from HyperFilmFilters, which adds the film filters.

## What it does

| Feature | What changes in the camera |
| ------- | -------------------------- |
| Palette and Parameters | The filter edit panel gets the Palette tab and the full Parameters list (tone, saturation, cold/warm, cyan/magenta, noise, soft light, texture, vignette), plus saving, sharing and importing filter presets. A preset saved in the Leica UI is shown in the filter strip by its thumbnail only (the Leica UI cannot show a text name for it). The two tabs are made as wide as their labels need (the camera makes them 60 dp wide, which fits two Chinese words, not "Palette" and "Parameters"). |
| Original colour style | "Original" appears next to Leica Authentic and Leica Vibrant in the photography style picker. In the portrait style picker it has its own portrait badge (the portrait frame and person with ORIG), matching Master (MSTR) and Leica (LEICA). In the Leica UI it gets its own "ORIG" badge, because the camera would otherwise draw it as the Authentic badge. |
| Leica Essential mode in the standard UI | The Leica Essential mode (the M3/M9 camera) is added to the standard UI's mode strip, which only the Leica UI has. See Use. |
| Portrait Mode EV adjustment | Enables the EV adjustment button and slider in Portrait Mode, adds Portrait to Retain EV settings, and adds EV to **Settings → Camera Ring → Portrait**. |
| Leica Essential CMOS (M10R), off by default | "CMOS" is added to the Leica Essential style list, between B&W (M3) and CCD (M9), once enabled (see Use). |

Original colour style and CMOS only change the photo if the phone's camera hardware layer implements them. The camera sends the chosen style to the hardware layer; the module only makes the choice available.

**CMOS is off by default.** The Xiaomi 17 Ultra's hardware layer (`camera.qcom.core.so`, `com.qti.chi.override.so`) has the Leica Essential processing for M3 and M9 only. A CMOS shot comes back as an ordinary picture, without the Leica processing and without the `legendmode` tag the Gallery uses for its LEICA button. Enable it only to experiment, or on a phone whose firmware supports it.

## Camera versions

The module does not check the camera's version number. Each feature looks for what it needs and is skipped, with a log line, when it is not there.

| Feature | How it is found | Version dependence |
| ------- | --------------- | ------------------ |
| Palette and Parameters | The system property `camera.feature.styleVersion`, which the camera reads to decide whether to build the full Parameters list. | None. |
| Original colour style | The camera characteristic `xiaomi.capabilities.stylizationTypeMask`, bit 3. The Pro Mode support hook (`n9.g.I2(n9.f)` on 6.7.000500.0, `n9.f.I2(n9.e)` on 6.7.000710.0) and the Leica UI badge hook (the style list `s2.m`: `o()` and `r(String)` before, `l()` and `p(String)` from 6.7.000710.0) use layouts. | Bit 3: none. Hooks: tested on 6.7.000500.0; 6.7.000710.0 layout added in 1.0.14 (it fixes the Leica Original badge, which came back as the Authentic one after the update) and tested on a Xiaomi 17 Ultra (OS4.0.9.0). From 1.0.15 the callers of the support check (`s2.m`, `v2.r`, `aa.A2`, `t6.C`) are deoptimized, because ART can inline the tiny check into them after an update and skip the hook; on OS4.0.9.0 Original had disappeared until this. |
| Essential mode in the standard UI | On unless `camera.feature.essential_std` is 0. The mode order class (`v2.S`, `v2.M` from 6.7.000710.0; its order method is found by its shape) and `LegendaryEnter`. | Tested: camera 6.7.000500.0. 6.7.000710.0: tested on a Xiaomi 17 Ultra (OS4.0.9.0) in 1.0.14. |
| Portrait Mode EV & Camera Ring | `DataItemFeature` (`Te.b.d2()` on 6.7.000500.0, `Te.b.c2()` on 6.7.000710.0, `Pe.b.k2()` on 6.8) and `ValueListDataFactory` (`com.android.camera.fragment.settings.h`, `settings.e` on 6.7.000710.0). | Tested: camera 6.7.000500.0. 6.7.000710.0: tested on a Xiaomi 17 Ultra (OS4.0.9.0) in 1.0.14. From 1.0.16 the callers of the portrait EV check (`s2.D0`, `t6.V0`, `PortraitModule`, `RetainCameraStatusFragment`) are deoptimized, because ART can inline the tiny check into them and skip the hook; the Camera Ring EV setting was shown but rotating the ring did nothing until this. |
| CMOS (M10R) | Only when `camera.feature.m10r` is 1. The Leica Essential list class, by a layout ("profile") that names it. | Tested: camera 6.7.000280.0 (HyperOS 4.0.5.0). 6.7.000070.0 already has the entry. |

When the Leica Essential list is not one the module knows, it leaves the camera unchanged and shows a toast in Camera, once per camera version.

### Profile tables (older cameras stay supported)

Older camera builds keep working because every layout stays in the code: a new build adds a row, it never replaces one. Each table is keyed by a camera version prefix, and the longest matching prefix wins.

| Table (in `ModuleMain.java`) | What it holds | Builds covered |
| ---------------------------- | ------------- | -------------- |
| `LEGEND_PROFILES` | Leica Essential list class (CMOS entry) | `6.7` (6.7.000070.0, 6.7.000280.0) |
| `STYLE_PROFILES` | Style list `s2.m` badge methods | `6.7` (`o`, `r`), `6.7.000710` (`l`, `p`) |
| `ORIGINAL_SUPPORT_PROFILES` | Pro Mode "Original supported" check | `6.7` (`n9.g.I2`), `6.7.000710` (`n9.f.I2`) |
| `PORTRAIT_EV_PROFILES` | `DataItemFeature` portrait EV check | `6.7` (`Te.b.d2`), `6.7.000710` (`Te.b.c2`), `6.8` (`Pe.b.k2`, 6.8.002090.2, from static code) |
| `VALUE_LIST_FACTORY_CLASSES` | Camera Ring value list factory | `settings.h`, `settings.e` (6.7.000710.0) |

The Leica UI name-style class (`fragment.G` up to 6.7.000500.0, a new class from 6.7.000710.0) and the mode order class (`v2.S`, `v2.M` from 6.7.000710.0) follow the same rule: both names are tried.

When a new camera build moves something, add a row or a class name beside the old ones, find the new names by comparing the decompiled camera with the previous build, and leave the old entries and the `deoptimize` calls as they are. The `deoptimize` calls only apply to the 6.7.000710.0 layout, so older builds run exactly as before.

## How it works

1. **Palette and Parameters.** The camera reads `camera.feature.styleVersion` through `android.os.SystemProperties` and builds the full Parameters list when it is 2 or more. The module returns 2 for that key when the real value is lower. The same effect without the module is `setprop camera.feature.styleVersion 2` as root, which resets on reboot.
2. **Original colour style.** The camera shows Original only when bit 3 of `xiaomi.capabilities.stylizationTypeMask` is set. The module sets the bit when the camera reads the characteristic, and also hooks the camera's "Original supported" check (`n9.g.I2(n9.f)` on 6.7.000500.0, `n9.f.I2(n9.e)` on 6.7.000710.0) so physical rear cameras (used in Pro Mode) that omit `stylizationTypeMask` from their characteristics also expose Original. The 4.0.9.0 hardware layer reports a mask of 6 (bits 1 and 2) for the back camera in `/odm/etc/camera/nezha/bokehsettings.json`, so the camera hides Original (and the Original portrait style) by itself; the hook is what brings both back. Since 1.0.15 the callers of that check are deoptimized so ART cannot inline it past the hook (the first call is logged as `Original support: first call`).
3. **CMOS.** The camera's Leica Essential list is built in `s2.A`. In this build the CMOS entry is compiled out, along with three of its images. The module appends the entry right after the camera builds that list (not when it is read: the style picker keeps the list and counts its items once, so growing it later crashes the picker); the item class has no constructor in this build, so the instance is made without one, and answers the three image ids from its own assets. The new entry starts as a copy of the CCD (M9) entry, so the fields the Leica UI and the standard UI fill in are there, with the CMOS strings and images swapped in. The CMOS title string is also missing from this build, so the module supplies it ("Modern vintage", in the phone's language where the camera had a translation).
4. **Original badge.** The Leica UI picks a badge from a mapping that knows only two styles, so Original shares the Authentic badge. The module swaps the three image ids of the Original item for its own vector badge, and does the same for the badge the camera shows in the top bar for the chosen style, only when the camera picked an Authentic Leica UI drawable for Original. The style list is `s2.m`; its methods for the chosen style's badge and for a given style's badge are `o()` and `r(String)` on 6.7.000500.0 and `l()` and `p(String)` on 6.7.000710.0. The module looks both up before it hooks anything, so a layout that does not fit leaves no hook behind.
5. **Portrait Mode EV & Camera Ring.** All Portrait Mode EV UI, slider, ring scroll, and capture code is already in the camera, gated behind `DataItemFeature.d2()` (`Te.b.d2()` on 6.7.000500.0, `Te.b.c2()` on 6.7.000710.0; `d2()` is an empty method in that build). Returning `true` from that method enables EV in Portrait Mode without affecting other modes. The module also hooks `com.android.camera.fragment.settings.h.b(String)` (`settings.e.b(String)` on 6.7.000710.0) to inject `"attr_ev"` (using the localized EV label from Photo mode) into the Camera Ring Portrait options list (`pref_camera_handle_ring_function_mode_171`).

The Leica UI used to crash when its filter strip reached a preset you saved, because the camera's name-picture class (`fragment.G`, method `h(String)`) was a placeholder that threw "An operation is not implemented". The module replaced it with a harmless method so the preset shows by its thumbnail. From camera 6.7.000710.0 the camera implements that method itself (class `fragment.I`), so the module no longer hooks it there.

## Use

1. Install the module and enable it in LSPosed or Vector. Set its scope to **Camera** only.
2. Force-stop Camera and open it again.

To add the CMOS entry to the Leica Essential list, run as root and force-stop Camera:

```bash
su -c "setprop camera.feature.m10r 1"
```

It resets on reboot (set it to 0 or reboot to turn it off). To keep it, run the command from a boot script such as Magisk's `service.sh`.

The Leica Essential mode is added to the standard UI's mode strip, in front of "More", with no setting needed. To turn it off, run as root and force-stop Camera:

```bash
su -c "setprop camera.feature.essential_std 0"
```

The setting resets on reboot (the mode comes back). Tested on camera 6.7.000500.0 (Xiaomi 17 Ultra, standard UI); also checked on 6.7.000710.0 (1.0.15).

If the camera misbehaves, disable the module and force-stop Camera to restore the stock behaviour.

## Logs

The module logs to logcat under the tag `HyperCameraMod`:

```bash
su -c "logcat -d | grep HyperCameraMod"
```

## Build

A Gradle module in this repository. It needs the Android SDK (compileSdk 37, build-tools 37.0.0); put `sdk.dir=...` in `local.properties`, then:

```bash
./gradlew :cameramod:assembleRelease
```

## Disclaimer

An unofficial community module, not affiliated with Xiaomi or Leica. The three CMOS images in `src/main/assets/m10r` are taken from Xiaomi Camera. It hooks internal camera code and is provided as is, for personal use. Use it at your own risk.
