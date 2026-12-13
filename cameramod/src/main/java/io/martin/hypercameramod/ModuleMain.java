package io.martin.hypercameramod;

import android.app.Application;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.hardware.camera2.CameraCharacteristics;
import android.content.res.Resources;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.ZipFile;

import io.github.libxposed.api.XposedModule;

// Turns on three things the camera already contains but leaves off for this phone:
//  1. the Palette and Parameters filter panel (it needs the system property
//     camera.feature.styleVersion to be 2 or more, which the camera reads through
//     android.os.SystemProperties),
//  2. the "Original" colour style next to Leica Authentic and Leica Vibrant (bit 3 of the camera
//     characteristic xiaomi.capabilities.stylizationTypeMask, which this phone's camera hardware
//     layer does not set),
//  3. the Leica Essential CMOS (M10R) style, whose list entry is compiled out of this build. Off
//     unless the system property camera.feature.m10r is 1: the hardware layer of the 17 Ultra
//     has no M10R processing, so the style only gives a plain picture.
// Each part is independent; one that does not fit the camera build is skipped and logged.
public class ModuleMain extends XposedModule {
    private static final String TAG = "HyperCameraMod";

    // Event messages (they repeat on every list build or screen open) are logged only the first
    // few times; hook results and failures are always logged.
    private static final int LOG_FEW = 6;
    private final java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>
            logCounts = new java.util.concurrent.ConcurrentHashMap<>();

    private void logFew(String key, java.util.function.Supplier<String> message) {
        if (logCounts.computeIfAbsent(key, k -> new java.util.concurrent.atomic.AtomicInteger())
                .incrementAndGet() <= LOG_FEW) {
            log(Log.INFO, TAG, message.get());
        }
    }
    private static final String CAMERA_PACKAGE = "com.android.camera";

    // 1. Palette and Parameters
    private static final String STYLE_VERSION_KEY = "camera.feature.styleVersion";
    private static final int STYLE_VERSION = 2;

    // 2. Original colour style
    private static final String STYLIZATION_KEY = "xiaomi.capabilities.stylizationTypeMask";
    private static final int STYLIZATION_ORIGINAL = 1 << 3;

    // 3. M10R. The Leica Essential style list builds M3 (B&W) and M9 (CCD); a profile names where
    // that list and its item class live in one camera layout.
    private record LegendProfile(String name, String listClass, String itemClass,
                                 String stringIds, String imageIds) {
    }

    private static final LegendProfile[] LEGEND_PROFILES = {
            // Camera 6.7 (HyperOS 4): 6.7.000280.0 (tested), 6.7.000070.0 (has the item already).
            new LegendProfile("6.7", "s2.A", "com.android.camera.data.data.d", "ci.e", "ci.b"),
    };
    // The photography style picker (Leica Authentic, Leica Vibrant, and Original once its bit is
    // set). The Leica UI draws each as a badge from a mapping that knows only two values, so
    // Original comes out as the Authentic badge; the module swaps in its own "ORIG" badge.
    private record StyleProfile(String name, String listClass, String itemClass,
                                String currentIconMethod, String valueIconMethod) {
    }

    private static final StyleProfile[] STYLE_PROFILES = {
            new StyleProfile("6.7", "s2.m", "com.android.camera.data.data.d", "o", "r"),
            // Camera 6.7.000710.0: the badge methods are l() (chosen style) and p(String).
            new StyleProfile("6.7.000710", "s2.m", "com.android.camera.data.data.d", "l", "p"),
    };
    private static final String STYLE_ORIGINAL = "2";
    private static final String STYLE_AUTHENTIC = "1";
    private static final int ASSET_ORIGINAL_BADGE = 3;
    private static final int ASSET_ORIGINAL_PORTRAIT_BADGE = 4;
    private static volatile android.content.pm.ApplicationInfo moduleInfo;

    private static final String M10R = "M10R";
    private static final String M10R_ENABLE_KEY = "camera.feature.m10r";
    // The item's three images are not in builds that drop the item, so the module carries them: a
    // made-up resource id (this base plus an index into M10R_ASSETS) that ImageView.setImageResource
    // and Resources.getDrawable turn into the file from the module's assets.
    private static final int ASSET_ICON_BASE = 0x7e010000;
    private static final int ASSET_TEXT_BASE = 0x7e020000;   // the CMOS title string
    private static final String[] M10R_ASSETS = {"template", "icon", "text_icon"};
    private static final Map<Integer, Bitmap> ASSET_CACHE = new HashMap<>();
    private static volatile String moduleApk;

    // What did not work, shown to the user once per camera version.
    private static final String MSG_LEGEND =
            "The Leica Essential style list is different on this camera version, so the CMOS "
                    + "style was not added.";
    private final List<String> problems = new CopyOnWriteArrayList<>();
    private final AtomicBoolean noticeScheduled = new AtomicBoolean();

    private volatile boolean propertiesHooked;
    private volatile boolean tabsHooked;
    private volatile boolean modeListHooked;
    private volatile boolean nameStyleHooked;
    private volatile boolean stylizationHooked;
    private volatile boolean originalSupportHooked;
    private volatile boolean legendHooked;
    private volatile boolean assetsHooked;
    private volatile boolean styleHooked;
    private volatile boolean textHooked;
    private volatile boolean portraitEvHooked;
    private volatile boolean ringPortraitEvHooked;
    private final AtomicBoolean firstPortraitEvLogged = new AtomicBoolean();
    private final AtomicBoolean firstRingEvLogged = new AtomicBoolean();

    @Override
    public void onPackageLoaded(PackageLoadedParam param) {
        install("onPackageLoaded", param.getPackageName(), param.getDefaultClassLoader());
    }

    @Override
    public void onPackageReady(PackageReadyParam param) {
        install("onPackageReady", param.getPackageName(), param.getClassLoader());
        if (CAMERA_PACKAGE.equals(param.getPackageName())) {
            scheduleNotice();
        }
    }

    private void install(String stage, String pkg, ClassLoader loader) {
        if (!CAMERA_PACKAGE.equals(pkg) || loader == null) {
            return;
        }
        try {
            moduleInfo = getModuleApplicationInfo();
            moduleApk = moduleInfo.sourceDir;
        } catch (Throwable t) {
            log(Log.WARN, TAG, "cannot find the module APK: " + t);
        }
        installPropertyHook();
        installTabHook();
        installModeListHook(loader);
        installNameStyleHook(loader);
        installStylizationHook();
        installOriginalSupportHook(loader);
        installLegendHook(loader);
        installStyleHook(loader);
        installPortraitEvHook(stage, loader);
        installRingPortraitEvHook(stage, loader);
        if (!problems.isEmpty() && stage.equals("onPackageLoaded")) {
            // onPackageReady tries once more; report only what is still wrong after it
            problems.clear();
        }
    }

    // ---- 1. Palette and Parameters ----------------------------------------------------------

    private void installPropertyHook() {
        if (propertiesHooked) {
            return;
        }
        try {
            Class<?> props = Class.forName("android.os.SystemProperties");
            hook(props.getDeclaredMethod("getInt", String.class, int.class)).intercept(chain -> {
                Object result = chain.proceed();
                if (STYLE_VERSION_KEY.equals(chain.getArg(0)) && (Integer) result < STYLE_VERSION) {
                    return STYLE_VERSION;
                }
                return result;
            });
            hook(props.getDeclaredMethod("get", String.class, String.class)).intercept(chain -> {
                Object result = chain.proceed();
                if (STYLE_VERSION_KEY.equals(chain.getArg(0)) && parse(result) < STYLE_VERSION) {
                    return String.valueOf(STYLE_VERSION);
                }
                return result;
            });
            hook(props.getDeclaredMethod("get", String.class)).intercept(chain -> {
                Object result = chain.proceed();
                if (STYLE_VERSION_KEY.equals(chain.getArg(0)) && parse(result) < STYLE_VERSION) {
                    return String.valueOf(STYLE_VERSION);
                }
                return result;
            });
            propertiesHooked = true;
            log(Log.INFO, TAG, "hooked SystemProperties (" + STYLE_VERSION_KEY + " >= "
                    + STYLE_VERSION + ")");
        } catch (Throwable t) {
            log(Log.WARN, TAG, "cannot hook SystemProperties: " + t);
        }
    }

    private static int parse(Object value) {
        try {
            return value == null ? 0 : Integer.parseInt(value.toString().trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    // ---- 1b. Width of the Palette / Parameters tabs --------------------------------------------

    // The tab bar of the filter edit panel is a fixed 120 dp wide (two 60 dp tabs), made for two
    // Chinese words; longer words in other languages are cut off. When the panel is inflated, the
    // bar is made as wide as its longer label needs, and the indicator that slides between the
    // tabs gets the same width as one tab (the camera places the indicator from the bar's width).
    private static final String TAB_BAR_ID = "filter_edit_tab_bar";
    private static final String TAB_INDICATOR_ID = "filter_edit_tab_indicator";
    private static final float TAB_MARGIN_DP = 10f;     // space left and right of the longer label
    private static final float TAB_INDICATOR_EXTRA_DP = 2f;   // the indicator is 2 dp wider than a tab
    private volatile int tabBarId = -1;
    private volatile int tabIndicatorId;
    private final AtomicBoolean tabFailureLogged = new AtomicBoolean();

    private void installTabHook() {
        if (tabsHooked) {
            return;
        }
        try {
            Method inflate = LayoutInflater.class.getDeclaredMethod("inflate", int.class,
                    ViewGroup.class, boolean.class);
            hook(inflate).intercept(chain -> {
                Object result = chain.proceed();
                if (result instanceof View view) {
                    try {
                        widenTabs(view);
                    } catch (Throwable t) {
                        if (tabFailureLogged.compareAndSet(false, true)) {
                            log(Log.WARN, TAG, "cannot widen the filter edit tabs: " + t);
                        }
                    }
                }
                return result;
            });
            tabsHooked = true;
            log(Log.INFO, TAG, "hooked LayoutInflater.inflate (filter edit tab width)");
        } catch (Throwable t) {
            log(Log.WARN, TAG, "cannot hook LayoutInflater.inflate: " + t);
        }
    }

    private void widenTabs(View root) {
        Resources res = root.getResources();
        if (tabBarId < 0) {
            tabIndicatorId = res.getIdentifier(TAB_INDICATOR_ID, "id", CAMERA_PACKAGE);
            tabBarId = res.getIdentifier(TAB_BAR_ID, "id", CAMERA_PACKAGE);
        }
        if (tabBarId == 0 || tabIndicatorId == 0) {
            return;   // this camera has no such panel
        }
        if (!(root.findViewById(tabBarId) instanceof ViewGroup bar)) {
            return;
        }
        View indicator = bar.findViewById(tabIndicatorId);
        ViewGroup.LayoutParams barParams = bar.getLayoutParams();
        if (indicator == null || barParams == null || indicator.getLayoutParams() == null) {
            return;
        }
        float density = res.getDisplayMetrics().density;
        int tab = barParams.width / 2;   // the camera's own tab width
        int labels = 0;
        for (int i = 0; i < bar.getChildCount(); i++) {
            if (bar.getChildAt(i) instanceof TextView label) {
                labels++;
                int need = (int) Math.ceil(label.getPaint().measureText(label.getText().toString()))
                        + label.getPaddingStart() + label.getPaddingEnd()
                        + Math.round(2 * TAB_MARGIN_DP * density);
                tab = Math.max(tab, need);
            }
        }
        if (labels != 2 || tab * 2 == barParams.width) {
            return;
        }
        barParams.width = tab * 2;
        bar.setLayoutParams(barParams);
        ViewGroup.LayoutParams indicatorParams = indicator.getLayoutParams();
        indicatorParams.width = tab + Math.round(TAB_INDICATOR_EXTRA_DP * density);
        indicator.setLayoutParams(indicatorParams);
        final long dp = Math.round(tab * 2 / density);
        logFew("L281", () -> "filter edit tabs widened to " + dp + " dp");
    }

    // ---- 1b2. Presets in the Leica UI's filter strip ---------------------------------------------

    // The Leica UI shows a filter's name as a picture (com.android.camera.fragment.G, "image name
    // style"). A preset the user saves has no name picture, so the strip asks that class to show
    // its text name, and the method for that is a placeholder in this camera that throws
    // "An operation is not implemented", which closes the camera whenever the strip reaches the
    // preset. Without the exception the preset is shown by its thumbnail only; its name goes into
    // the thumbnail's content description.
    private void installNameStyleHook(ClassLoader loader) {
        if (nameStyleHooked) {
            return;
        }
        try {
            // The Leica UI's "image name style" is com.android.camera.fragment.G up to 6.7.000500,
            // where h(String) is a placeholder that throws. From 6.7.000710 the class is
            // fragment.I and h(String) is implemented (it hides the name image), so nothing needs
            // fixing there and the hook is not installed. R8 reuses the name G for an unrelated
            // class in that build, so a G without h(String) and an ImageView is not the one.
            Class<?> style = null;
            Method setName = null;
            try {
                Class<?> candidate = Class.forName("com.android.camera.fragment.G", false, loader);
                Method m = candidate.getDeclaredMethod("h", String.class);
                boolean hasImage = false;
                for (Field f : candidate.getDeclaredFields()) {
                    hasImage |= ImageView.class.isAssignableFrom(f.getType());
                }
                if (hasImage) {
                    style = candidate;
                    setName = m;
                }
            } catch (Throwable ignored) {
            }
            if (style == null) {
                log(Log.INFO, TAG, "Leica UI name style: the camera handles preset names itself");
                return;
            }
            Field image = null;
            for (Field f : style.getDeclaredFields()) {
                if (ImageView.class.isAssignableFrom(f.getType())) {
                    f.setAccessible(true);
                    image = f;
                }
            }
            Field imageField = image;
            hook(setName).intercept(chain -> {
                try {
                    if (imageField != null && imageField.get(chain.getThisObject()) instanceof ImageView view
                            && chain.getArg(0) instanceof String name) {
                        view.setContentDescription(name);
                    }
                } catch (Throwable ignored) {
                }
                return null;
            });
            nameStyleHooked = true;
            log(Log.INFO, TAG, "hooked " + style.getName() + ".h (preset names in the Leica UI)");
        } catch (Throwable t) {
            log(Log.WARN, TAG, "cannot hook the Leica UI name style: " + t);
        }
    }

    // ---- 1c. Leica Essential in the standard UI's mode list --------------------------------------

    // The camera registers the Essential mode (256) only when its support() answers true, which
    // is a device feature that is off when the Leica customisation is off, so the standard UI has
    // no such mode. Unless camera.feature.essential_std is set to 0, support() answers true, mode 256
    // is added to the standard UI's mode order (v2.S.y), in front of "More" (254), and the check
    // that decides between the strip and "More" (v2.S.E) accepts it.
    private static final String ESSENTIAL_STD_KEY = "camera.feature.essential_std";
    private static final int ESSENTIAL_MODE = 256;
    private static final int MORE_MODE = 254;
    private final AtomicBoolean modeListLogged = new AtomicBoolean();
    private final AtomicBoolean supportLogged = new AtomicBoolean();
    private final AtomicBoolean modeListReported = new AtomicBoolean();

    private void installModeListHook(ClassLoader loader) {
        if (modeListHooked) {
            return;
        }
        try {
            // The mode order class is renamed per build: v2.S up to 6.7.000500, v2.M in 6.7.000710.
            // Its order method is the one instance method that returns int[] and takes the mode
            // data (y(v2.T) before, w(v2.N) now), so it is found by shape, not by name.
            Class<?> list = null;
            Method order = null;
            for (String name : new String[]{"v2.S", "v2.M"}) {
                try {
                    Class<?> candidate = Class.forName(name, false, loader);
                    Method found = null;
                    for (Method m : candidate.getDeclaredMethods()) {
                        if (m.getReturnType() == int[].class && m.getParameterCount() == 1
                                && !Modifier.isStatic(m.getModifiers())) {
                            found = m;
                        }
                    }
                    if (found != null && candidate.getDeclaredMethod("E", int.class) != null) {
                        list = candidate;
                        order = found;
                        break;
                    }
                } catch (Throwable ignored) {
                }
            }
            if (list == null || order == null) {
                throw new NoSuchMethodException("mode order class (v2.S / v2.M)");
            }
            hook(order).intercept(chain -> {
                Object result = chain.proceed();
                if (!(result instanceof int[] modes) || !essentialStdEnabled()) {
                    return result;
                }
                for (int mode : modes) {
                    if (mode == ESSENTIAL_MODE) {
                        return result;
                    }
                }
                int at = modes.length;
                for (int i = 0; i < modes.length; i++) {
                    if (modes[i] == MORE_MODE) {
                        at = i;
                        break;
                    }
                }
                int[] extended = new int[modes.length + 1];
                System.arraycopy(modes, 0, extended, 0, at);
                extended[at] = ESSENTIAL_MODE;
                System.arraycopy(modes, at, extended, at + 1, modes.length - at);
                if (modeListLogged.compareAndSet(false, true)) {
                    log(Log.INFO, TAG, "added the Leica Essential mode to the mode order at "
                            + at + " of " + extended.length);
                }
                return extended;
            });
            // Whether a mode sits in the strip or under "More" is decided from a saved list of
            // all supported modes (written when the camera first ran) that does not hold 256, so
            // the check answers for the mode itself.
            Method visible = null;
            for (Method m : list.getDeclaredMethods()) {
                if (m.getName().equals("E") && m.getReturnType() == boolean.class
                        && m.getParameterCount() == 1 && m.getParameterTypes()[0] == int.class) {
                    visible = m;
                }
            }
            if (visible != null) {
                hook(visible).intercept(chain -> {
                    Object result = chain.proceed();
                    if (Boolean.FALSE.equals(result) && chain.getArg(0) instanceof Integer mode
                            && mode == ESSENTIAL_MODE && essentialStdEnabled()) {
                        return true;
                    }
                    return result;
                });
            }
            // The Essential entry is only registered when its support() answers true, which is a
            // device feature that is off with the Leica customisation (and so in the standard UI).
            try {
                Class<?> entry = Class.forName(
                        "com.android.camera.features.mode.legendary.LegendaryEnter", false, loader);
                Method support = entry.getDeclaredMethod("support");
                hook(support).intercept(chain -> {
                    Object result = chain.proceed();
                    if (Boolean.FALSE.equals(result) && essentialStdEnabled()) {
                        if (supportLogged.compareAndSet(false, true)) {
                            log(Log.INFO, TAG, "LegendaryEnter.support() was false, answering true");
                        }
                        return true;
                    }
                    return result;
                });
            } catch (Throwable t) {
                log(Log.WARN, TAG, "cannot hook LegendaryEnter.support: " + t);
            }
            // For the experiment: report what the camera's final mode list holds.
            try {
                Method build = list.getDeclaredMethod("C");
                Field strip = list.getDeclaredField("c");
                Field more = list.getDeclaredField("d");
                strip.setAccessible(true);
                more.setAccessible(true);
                Class<?> item = Class.forName("com.android.camera.data.data.d", false, loader);
                Field key = item.getDeclaredField("r");
                key.setAccessible(true);
                hook(build).intercept(chain -> {
                    Object result = chain.proceed();
                    if (essentialStdEnabled() && modeListReported.compareAndSet(false, true)) {
                        try {
                            Object self = chain.getThisObject();
                            log(Log.INFO, TAG, "mode list: all " + keys((List<?>) result, key)
                                    + ", strip " + keys((List<?>) strip.get(self), key)
                                    + ", more " + keys((List<?>) more.get(self), key));
                        } catch (Throwable t) {
                            log(Log.WARN, TAG, "cannot read the mode list: " + t);
                        }
                    }
                    return result;
                });
            } catch (Throwable t) {
                log(Log.WARN, TAG, "cannot hook the mode list builder: " + t);
            }
            modeListHooked = true;
            log(Log.INFO, TAG, "hooked " + list.getName() + "." + order.getName()
                    + (visible != null ? ", " + visible.getName() : "")
                    + " (mode order; " + ESSENTIAL_STD_KEY + ")");
        } catch (Throwable t) {
            log(Log.WARN, TAG, "cannot hook the mode order: " + t);
        }
    }

    // ---- 2. Original colour style -------------------------------------------------------------

    private void installStylizationHook() {
        if (stylizationHooked) {
            return;
        }
        try {
            Method method = CameraCharacteristics.class.getDeclaredMethod("get",
                    CameraCharacteristics.Key.class);
            hook(method).intercept(chain -> {
                Object result = chain.proceed();
                if (result instanceof Integer mask
                        && chain.getArg(0) instanceof CameraCharacteristics.Key<?> key
                        && STYLIZATION_KEY.equals(key.getName())
                        && (mask & STYLIZATION_ORIGINAL) == 0) {
                    return mask | STYLIZATION_ORIGINAL;
                }
                return result;
            });
            stylizationHooked = true;
            log(Log.INFO, TAG, "hooked CameraCharacteristics.get (" + STYLIZATION_KEY + " bit 3)");
        } catch (Throwable t) {
            log(Log.WARN, TAG, "cannot hook CameraCharacteristics.get: " + t);
        }
    }

    // Physical rear cameras used in Pro Mode (167) may omit xiaomi.capabilities.stylizationTypeMask
    // from their CameraCharacteristics keys, causing n9.f.F0(3) to return false without ever
    // calling CameraCharacteristics.get(). Hooking n9.g.I2(n9.f) makes Original available on all
    // back cameras (including Pro Mode) while leaving the front camera untouched.
    private record OriginalSupportProfile(String name, String helperClass, String methodName,
                                          String capClass, String charsField) {
    }

    // Classes whose methods call I2 (the Original colour style list and the portrait style list
    // build from it). I2 is tiny, so once ART has compiled these callers it can inline I2 and the
    // hook below is never reached; the callers are deoptimized so that they call I2 for real.
    private static final String[] ORIGINAL_CALLER_CLASSES_710 = {"s2.m", "v2.r", "aa.A2", "t6.C"};

    private static final OriginalSupportProfile[] ORIGINAL_SUPPORT_PROFILES = {
            // Camera 6.7 (HyperOS 4, Xiaomi 17 Ultra 6.7.000500.0).
            new OriginalSupportProfile("6.7", "n9.g", "I2", "n9.f", "d"),
            // Camera 6.7.000710.0: the helper is n9.f and the capability class n9.e.
            new OriginalSupportProfile("6.7.000710", "n9.f", "I2", "n9.e", "d"),
    };

    private void installOriginalSupportHook(ClassLoader loader) {
        if (originalSupportHooked) {
            return;
        }
        for (OriginalSupportProfile profile : ORIGINAL_SUPPORT_PROFILES) {
            try {
                Class<?> helper = Class.forName(profile.helperClass(), false, loader);
                Class<?> capClass = Class.forName(profile.capClass(), false, loader);
                Method target = helper.getDeclaredMethod(profile.methodName(), capClass);
                if (target.getReturnType() != boolean.class
                        || !Modifier.isStatic(target.getModifiers())) {
                    continue;
                }
                Field charsField = null;
                try {
                    Field f = field(capClass, profile.charsField());
                    if (CameraCharacteristics.class.isAssignableFrom(f.getType())) {
                        charsField = f;
                    }
                } catch (Throwable ignored) {
                }
                final Field chars = charsField;
                final AtomicBoolean firstCall = new AtomicBoolean();
                hook(target).intercept(chain -> {
                    Object cap = chain.getArg(0);
                    if (cap == null) {
                        return chain.proceed();
                    }
                    Object result = chain.proceed();
                    boolean back = Boolean.TRUE.equals(result) || isBackCamera(cap, chars);
                    if (firstCall.compareAndSet(false, true)) {
                        Log.i(TAG, "Original support: first call, camera said " + result
                                + ", answering " + back);
                    }
                    return back ? Boolean.TRUE : result;
                });
                originalSupportHooked = true;
                if (profile.name().equals("6.7.000710")) {
                    int deoptimized = 0;
                    for (String name : ORIGINAL_CALLER_CLASSES_710) {
                        try {
                            for (Method m : Class.forName(name, false, loader)
                                    .getDeclaredMethods()) {
                                if (!Modifier.isAbstract(m.getModifiers())
                                        && !Modifier.isNative(m.getModifiers())
                                        && deoptimize(m)) {
                                    deoptimized++;
                                }
                            }
                        } catch (Throwable t) {
                            log(Log.WARN, TAG, "cannot deoptimize " + name + ": " + t);
                        }
                    }
                    log(Log.INFO, TAG, "deoptimized " + deoptimized
                            + " callers of Original support so the hook is not inlined away");
                }
                log(Log.INFO, TAG, "hooked " + profile.helperClass() + "." + profile.methodName()
                        + "(" + profile.capClass() + ") [Original style on back/Pro cameras, layout "
                        + profile.name() + "]");
                return;
            } catch (Throwable t) {
                log(Log.WARN, TAG, "Original support layout " + profile.name()
                        + " does not match: " + t);
            }
        }
    }

    private static boolean isBackCamera(Object cap, Field charsField) {
        if (charsField == null) {
            return true;
        }
        try {
            Object raw = charsField.get(cap);
            if (raw instanceof CameraCharacteristics c) {
                Integer facing = c.get(CameraCharacteristics.LENS_FACING);
                return !Integer.valueOf(CameraCharacteristics.LENS_FACING_FRONT).equals(facing);
            }
        } catch (Throwable ignored) {
        }
        return true;
    }

    // ---- 3. Leica Essential CMOS (M10R) ---------------------------------------------------------

    // Read on every build of the list, so setprop takes effect the next time Camera starts.
    private boolean m10rEnabled() {
        return propertyOn(M10R_ENABLE_KEY);
    }

    private static List<String> keys(List<?> items, Field key) throws IllegalAccessException {
        List<String> out = new java.util.ArrayList<>();
        for (Object item : items) {
            out.add(String.valueOf(key.get(item)));
        }
        return out;
    }

    // On unless camera.feature.essential_std is 0.
    private static boolean essentialStdEnabled() {
        try {
            Class<?> props = Class.forName("android.os.SystemProperties");
            return !"0".equals(props.getMethod("get", String.class, String.class)
                    .invoke(null, ESSENTIAL_STD_KEY, "1"));
        } catch (Throwable t) {
            return true;
        }
    }

    private static boolean propertyOn(String key) {
        try {
            Class<?> props = Class.forName("android.os.SystemProperties");
            return "1".equals(props.getMethod("get", String.class, String.class)
                    .invoke(null, key, "0"));
        } catch (Throwable t) {
            return false;
        }
    }

    private void installLegendHook(ClassLoader loader) {
        if (legendHooked) {
            return;
        }
        for (LegendProfile profile : LEGEND_PROFILES) {
            try {
                Class<?> list = Class.forName(profile.listClass(), false, loader);
                Method getItems = list.getDeclaredMethod("getItems");
                // The list is filled by one method that takes the camera's mode data. The list is
                // extended right after that: the style picker's adapter keeps the list and counts
                // its items once, so growing it on a later read breaks the picker.
                Method build = findBuilder(list);
                Class<?> item = Class.forName(profile.itemClass(), false, loader);
                allocate(item);   // fail now, not in the hook, if instances cannot be made
                Field key = field(item, "r");
                Field title = field(item, "l");
                Field alias = field(item, "m");
                Field intro = field(item, "n");
                Field image = field(item, "g");
                Field template = field(item, "h");
                Field icon = field(item, "i");
                Field textIcon = field(item, "c");
                Class<?> strings = Class.forName(profile.stringIds(), false, loader);
                Class<?> images = Class.forName(profile.imageIds(), false, loader);

                hook(build).intercept(chain -> {
                    Object result = chain.proceed();
                    if (!m10rEnabled()) {
                        return result;
                    }
                    try {
                        if (getItems.invoke(chain.getThisObject()) instanceof List<?> raw) {
                            @SuppressWarnings("unchecked")
                            List<Object> items = (List<Object>) raw;
                            Object ccd = null;
                            for (Object entry : items) {
                                if (M10R.equals(key.get(entry))) {
                                    return result;
                                }
                                if ("M9".equals(key.get(entry))) {
                                    ccd = entry;
                                }
                            }
                            if (ccd == null) {
                                return result;
                            }
                            // Start from the CCD (M9) item, so every field the camera's theme
                            // fills in is there, then swap in the CMOS equivalents.
                            Object entry = allocate(item);
                            for (Field f : item.getDeclaredFields()) {
                                if (!java.lang.reflect.Modifier.isStatic(f.getModifiers())) {
                                    f.setAccessible(true);
                                    f.set(entry, f.get(ccd));
                                }
                            }
                            key.set(entry, M10R);
                            // The CMOS title string is not in this build's resources: the
                            // module supplies it (see installTextHook).
                            title.setInt(entry, ASSET_TEXT_BASE);
                            alias.setInt(entry, swap(strings, alias.getInt(ccd), "legend_ccd_alias",
                                    "legend_cmos_alias"));
                            intro.setInt(entry, swap(strings, intro.getInt(ccd), "m9", "m10r"));
                            image.setInt(entry, swap(images, image.getInt(ccd), "m9", "m10r"));
                            template.setInt(entry, ASSET_ICON_BASE);
                            icon.setInt(entry, ASSET_ICON_BASE | 1);
                            textIcon.setInt(entry, ASSET_ICON_BASE | 2);
                            items.add(Math.min(1, items.size()), entry);   // after M3, before M9
                            logFew("L724", () -> "added the M10R (CMOS) style to the Leica Essential list");
                        }
                    } catch (Throwable t) {
                        log(Log.ERROR, TAG, "could not add the M10R style", t);
                    }
                    return result;
                });
                legendHooked = true;
                installAssetHooks();
                installTextHook();
                log(Log.INFO, TAG, "hooked " + profile.listClass() + "." + build.getName()
                        + " (Leica Essential, layout " + profile.name() + ")");
                return;
            } catch (Throwable t) {
                log(Log.WARN, TAG, "Leica Essential layout " + profile.name()
                        + " does not match: " + t);
            }
        }
        log(Log.WARN, TAG, "the Leica Essential style list is not one this module knows; "
                + "the CMOS style is not added");
        if (m10rEnabled() && !problems.contains(MSG_LEGEND)) {
            problems.add(MSG_LEGEND);   // only worth a notice when the CMOS entry was asked for
        }
    }

    // The method that fills a component's item list: not static, returns nothing and takes one
    // argument (the mode data). Named differently in each build.
    private static Method findBuilder(Class<?> cls) throws NoSuchMethodException {
        Method found = null;
        for (Method m : cls.getDeclaredMethods()) {
            Class<?> param = m.getParameterCount() == 1 ? m.getParameterTypes()[0] : null;
            // The argument is the mode data, but the build erases its type to Object
            if (m.getReturnType() == void.class && param != null
                    && !java.lang.reflect.Modifier.isStatic(m.getModifiers())
                    && !m.isSynthetic()
                    && (param == Object.class
                    || param.getName().startsWith("com.android.camera.data.data."))) {
                if (found != null) {
                    throw new NoSuchMethodException("more than one list builder in " + cls.getName());
                }
                found = m;
            }
        }
        if (found == null) {
            throw new NoSuchMethodException("no list builder in " + cls.getName());
        }
        return found;
    }

    // The id of the camera resource that matches the CCD one in the same id class (by the name the
    // id class gives it): the name with "from" replaced by "to", or the id itself when there is no
    // such resource.
    private static int swap(Class<?> ids, int id, String from, String to) {
        try {
            for (Field f : ids.getFields()) {
                if (f.getType() == int.class && f.getInt(null) == id) {
                    String name = f.getName().contains(from) && !f.getName().equals(from)
                            ? f.getName().replace(from, to)
                            : f.getName().equals(from) ? to : f.getName();
                    return ids.getField(name).getInt(null);
                }
            }
        } catch (Throwable ignored) {
        }
        return id;
    }

    // Texts the camera build does not have: a made-up string id (this base) answered from the
    // module's own strings, in the phone's language.
    private void installTextHook() {
        if (textHooked) {
            return;
        }
        try {
            Method getText = Resources.class.getDeclaredMethod("getText", int.class);
            hook(getText).intercept(chain -> {
                int id = (Integer) chain.getArg(0);
                if ((id & 0xFFFF0000) != ASSET_TEXT_BASE) {
                    return chain.proceed();
                }
                try {
                    Application app = currentApplication();
                    Resources own = app.getPackageManager().getResourcesForApplication(moduleInfo);
                    return own.getText(R.string.m10r_title);
                } catch (Throwable t) {
                    return "CMOS";
                }
            });
            textHooked = true;
        } catch (Throwable t) {
            log(Log.WARN, TAG, "cannot hook Resources.getText: " + t);
        }
    }

    // The camera's item class has no constructor in this build (the build inlined the empty one
    // away), so an instance is made without calling one; the fields are all set by the caller.
    private static Object allocate(Class<?> cls) throws ReflectiveOperationException {
        Class<?> unsafe = Class.forName("sun.misc.Unsafe");
        Field the = unsafe.getDeclaredField("theUnsafe");
        the.setAccessible(true);
        return unsafe.getMethod("allocateInstance", Class.class).invoke(the.get(null), cls);
    }

    private static Field field(Class<?> cls, String name) throws NoSuchFieldException {
        Field field = cls.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private void installStyleHook(ClassLoader loader) {
        if (styleHooked) {
            return;
        }
        for (StyleProfile profile : STYLE_PROFILES) {
            try {
                Class<?> list = Class.forName(profile.listClass(), false, loader);
                Method getItems = list.getDeclaredMethod("getItems");
                Class<?> item = Class.forName(profile.itemClass(), false, loader);
                Field key = field(item, "r");
                Field[] images = {field(item, "c"), field(item, "g"), field(item, "h")};
                // Look up every method first, so a layout that does not fit leaves no hook behind.
                Method getValue = list.getMethod("getComponentValue", int.class);
                Method currentIcon = list.getDeclaredMethod(profile.currentIconMethod());
                Method valueIcon = list.getDeclaredMethod(profile.valueIconMethod(), String.class);
                if (currentIcon.getReturnType() != int.class
                        || valueIcon.getReturnType() != int.class) {
                    throw new NoSuchMethodException("badge methods of " + list.getName());
                }

                hook(getItems).intercept(chain -> {
                    Object result = chain.proceed();
                    try {
                        if (result instanceof List<?> items) {
                            Object original = null;
                            Object authentic = null;
                            for (Object entry : items) {
                                if (STYLE_ORIGINAL.equals(key.get(entry))) {
                                    original = entry;
                                } else if (STYLE_AUTHENTIC.equals(key.get(entry))) {
                                    authentic = entry;
                                }
                            }
                            // Only when Original really shares the Authentic Leica UI badge
                            if (original != null && authentic != null
                                    && images[0].getInt(original) == images[0].getInt(authentic)
                                    && isLeicaBadge(images[0].getInt(original))) {
                                int badge = originalBadge(images[0].getInt(original));
                                for (Field f : images) {
                                    f.setInt(original, badge);
                                }
                                logFew("L874", () -> "gave the Original colour style its own Leica UI badge");
                            }
                        }
                    } catch (Throwable t) {
                        log(Log.ERROR, TAG, "could not fix the Original colour style badge", t);
                    }
                    return result;
                });
                // The badge of the chosen style (top bar) and of a given style come from two more
                // methods of the same component, with the same two-value mapping.
                hook(currentIcon).intercept(chain -> {
                    Object result = chain.proceed();
                    try {
                        if (result instanceof Integer id && isLeicaBadge(id)
                                && STYLE_ORIGINAL.equals(getValue.invoke(chain.getThisObject(), 253))) {
                            return originalBadge(id);
                        }
                    } catch (Throwable t) {
                        log(Log.ERROR, TAG, "could not fix the chosen style badge", t);
                    }
                    return result;
                });
                hook(valueIcon).intercept(chain -> {
                    Object result = chain.proceed();
                    try {
                        if (result instanceof Integer id && isLeicaBadge(id)
                                && STYLE_ORIGINAL.equals(chain.getArg(0))) {
                            return originalBadge(id);
                        }
                    } catch (Throwable t) {
                        log(Log.ERROR, TAG, "could not fix the style badge", t);
                    }
                    return result;
                });
                styleHooked = true;
                installAssetHooks();
                log(Log.INFO, TAG, "hooked " + profile.listClass() + ".getItems (colour styles, "
                        + "layout " + profile.name() + ")");
                return;
            } catch (Throwable t) {
                log(Log.WARN, TAG, "colour style layout " + profile.name()
                        + " does not match: " + t);
            }
        }
    }

    // The badge for Original: the portrait styles (Master, Leica) have their own badges, with the
    // portrait frame above the name, so when the badge being replaced is a portrait one, Original
    // gets a portrait badge as well.
    private static int originalBadge(int sharedBadge) {
        boolean portrait = false;
        try {
            Application app = currentApplication();
            portrait = app != null
                    && app.getResources().getResourceEntryName(sharedBadge).contains("portrait");
        } catch (Throwable ignored) {
        }
        return ASSET_ICON_BASE | (portrait ? ASSET_ORIGINAL_PORTRAIT_BADGE : ASSET_ORIGINAL_BADGE);
    }

    // The Leica UI's badges are the drawables whose names end in _lc_sp
    private static boolean isLeicaBadge(int id) {
        try {
            Application app = currentApplication();
            return app != null && app.getResources().getResourceEntryName(id).endsWith("_lc_sp");
        } catch (Throwable t) {
            return false;
        }
    }

    // The item's images are made-up resource ids, answered here wherever the camera loads them:
    // ImageView.setImageResource (the style picker) and Resources.getDrawable.
    private void installAssetHooks() {
        if (assetsHooked) {
            return;
        }
        try {
            Method getDrawable = Resources.class.getDeclaredMethod("getDrawable", int.class,
                    Resources.Theme.class);
            hook(getDrawable).intercept(chain -> {
                int id = (Integer) chain.getArg(0);
                if ((id & 0xFFFF0000) != ASSET_ICON_BASE) {
                    return chain.proceed();
                }
                return assetDrawable((Resources) chain.getThisObject(), id & 0xFFFF);
            });
            // AppCompat image views (the top bar) look the id up with getValue before they load
            // the drawable, and fail on an id that is not in any resource table; give them a
            // harmless value so they go on to load the drawable, which is answered above.
            Method getValue = Resources.class.getDeclaredMethod("getValue", int.class,
                    android.util.TypedValue.class, boolean.class);
            hook(getValue).intercept(chain -> {
                int id = (Integer) chain.getArg(0);
                if ((id & 0xFFFF0000) != ASSET_ICON_BASE) {
                    return chain.proceed();
                }
                android.util.TypedValue value = (android.util.TypedValue) chain.getArg(1);
                value.type = android.util.TypedValue.TYPE_INT_DEC;
                value.data = 0;
                value.string = null;
                value.resourceId = id;
                value.assetCookie = 0;
                value.changingConfigurations = 0;
                return null;
            });
            Method setImage = ImageView.class.getDeclaredMethod("setImageResource", int.class);
            hook(setImage).intercept(chain -> {
                int id = (Integer) chain.getArg(0);
                if ((id & 0xFFFF0000) != ASSET_ICON_BASE) {
                    return chain.proceed();
                }
                ImageView view = (ImageView) chain.getThisObject();
                view.setImageDrawable(assetDrawable(view.getResources(), id & 0xFFFF));
                return null;
            });
            assetsHooked = true;
        } catch (Throwable t) {
            log(Log.WARN, TAG, "cannot hook the image loading for the M10R images: " + t);
        }
    }

    // One of the M10R images, read from the module's own APK.
    private static synchronized Drawable assetDrawable(Resources resources, int index) {
        if (index == ASSET_ORIGINAL_BADGE || index == ASSET_ORIGINAL_PORTRAIT_BADGE) {
            try {
                Application app = currentApplication();
                Resources own = app.getPackageManager().getResourcesForApplication(moduleInfo);
                return own.getDrawable(index == ASSET_ORIGINAL_PORTRAIT_BADGE
                        ? R.drawable.ic_cvtype_original_portrait_lc_sp
                        : R.drawable.ic_cvtype_original_lc_sp, null);
            } catch (Throwable t) {
                Log.w(TAG, "cannot load the Original badge: " + t);
                return new ColorDrawable(Color.TRANSPARENT);
            }
        }
        Bitmap bitmap = ASSET_CACHE.get(index);
        if (bitmap == null) {
            try (ZipFile zip = new ZipFile(moduleApk)) {
                var entry = zip.getEntry("assets/m10r/" + M10R_ASSETS[index] + ".webp");
                try (var in = zip.getInputStream(entry)) {
                    bitmap = BitmapFactory.decodeStream(in);
                }
                // The images are the camera's xhdpi ones; saying so lets the drawable scale them
                // to the screen the way the camera's own resources are scaled.
                bitmap.setDensity(android.util.DisplayMetrics.DENSITY_XHIGH);
                ASSET_CACHE.put(index, bitmap);
            } catch (Throwable t) {
                Log.w(TAG, "cannot read the M10R image " + index + ": " + t);
                return new ColorDrawable(Color.TRANSPARENT);
            }
        }
        return new BitmapDrawable(resources, bitmap);
    }

    // ---- 5. Portrait Mode EV & Camera Ring Portrait EV ---------------------------------------

    private record PortraitEvProfile(String name, String featureClass, String portraitEvMethod) {
    }

    private static final PortraitEvProfile[] PORTRAIT_EV_PROFILES = {
            // Camera 6.7 (HyperOS 4, Xiaomi 17 Ultra 6.7.000500.0)
            new PortraitEvProfile("6.7", "Te.b", "d2"),
            // Camera 6.7.000710.0 (d2 is an empty method there; the check moved to c2)
            new PortraitEvProfile("6.7.000710", "Te.b", "c2"),
            // Camera 6.8 (Xiaomi 18 Pro 6.8.002090.2)
            new PortraitEvProfile("6.8", "Pe.b", "k2"),
    };

    private static final String[] VALUE_LIST_FACTORY_CLASSES = {
            "com.android.camera.fragment.settings.h",
            // Camera 6.7.000710.0
            "com.android.camera.fragment.settings.e",
    };
    // Callers of the portrait EV check (Te.b.c2 is tiny, so ART can inline it past the hook once
    // they are compiled): the ring/grip scroll handler and the EV availability check, the
    // portrait module and the Retain EV settings screen.
    private static final String[] PORTRAIT_EV_CALLER_CLASSES_710 = {
            "s2.D0", "t6.V0", "com.android.camera.features.mode.portrait.PortraitModule",
            "com.android.camera.fragment.settings.common.RetainCameraStatusFragment"};
    private static final String RING_PORTRAIT_KEY = "pref_camera_handle_ring_function_mode_171";
    private static final String RING_PHOTO_KEY = "pref_camera_handle_ring_function_mode_163";
    private static final String ATTR_EV = "attr_ev";
    private static final String ATTR_ZOOM_SEGMENT = "attr_zoom_segment";

    private void installPortraitEvHook(String stage, ClassLoader loader) {
        if (portraitEvHooked) {
            return;
        }
        for (PortraitEvProfile profile : PORTRAIT_EV_PROFILES) {
            if (tryHookPortraitEvProfile(stage, loader, profile)) {
                portraitEvHooked = true;
                return;
            }
        }
        log(Log.WARN, TAG, stage + ": no matching DataItemFeature portrait EV profile found");
    }

    private boolean tryHookPortraitEvProfile(
            String stage, ClassLoader loader, PortraitEvProfile profile) {
        Class<?> featureClass;
        try {
            featureClass = Class.forName(profile.featureClass(), false, loader);
        } catch (ClassNotFoundException e) {
            return false;
        }
        if (!looksLikeDataItemFeature(featureClass, loader)) {
            return false;
        }
        Method target;
        try {
            target = featureClass.getDeclaredMethod(profile.portraitEvMethod());
        } catch (NoSuchMethodException e) {
            return false;
        }
        if (target.getReturnType() != boolean.class || Modifier.isStatic(target.getModifiers())) {
            return false;
        }
        try {
            hook(target).intercept(chain -> {
                if (firstPortraitEvLogged.compareAndSet(false, true)) {
                    log(Log.INFO, TAG, "intercepted " + profile.featureClass() + "."
                            + profile.portraitEvMethod() + "() -> true");
                }
                return true;
            });
            log(Log.INFO, TAG, stage + ": hooked " + profile.featureClass() + "."
                    + profile.portraitEvMethod() + "() [portrait EV, profile " + profile.name() + "]");
            if (profile.name().equals("6.7.000710")) {
                int deoptimized = 0;
                for (String name : PORTRAIT_EV_CALLER_CLASSES_710) {
                    try {
                        for (Method m : Class.forName(name, false, loader).getDeclaredMethods()) {
                            if (!Modifier.isAbstract(m.getModifiers())
                                    && !Modifier.isNative(m.getModifiers()) && deoptimize(m)) {
                                deoptimized++;
                            }
                        }
                    } catch (Throwable t) {
                        log(Log.WARN, TAG, "cannot deoptimize " + name + ": " + t);
                    }
                }
                log(Log.INFO, TAG, "deoptimized " + deoptimized
                        + " callers of portrait EV so the hook is not inlined away");
            }
            return true;
        } catch (Throwable t) {
            log(Log.WARN, TAG, stage + ": failed to hook " + profile.featureClass() + "."
                    + profile.portraitEvMethod() + "(): " + t);
            return false;
        }
    }

    private static boolean looksLikeDataItemFeature(Class<?> cls, ClassLoader loader) {
        try {
            Class<?> holder = Class.forName(cls.getName() + "$b", false, loader);
            for (Field f : holder.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers()) && f.getType() == cls) {
                    return true;
                }
            }
        } catch (ClassNotFoundException ignored) {
        }
        return false;
    }

    private void installRingPortraitEvHook(String stage, ClassLoader loader) {
        if (ringPortraitEvHooked) {
            return;
        }
        for (String className : VALUE_LIST_FACTORY_CLASSES) {
            Class<?> factoryClass;
            try {
                factoryClass = Class.forName(className, false, loader);
            } catch (ClassNotFoundException e) {
                continue;
            }
            Method factoryMethod = findValueListFactoryMethod(factoryClass);
            if (factoryMethod == null) {
                continue;
            }
            try {
                hook(factoryMethod).intercept(chain -> {
                    Object result = chain.proceed();
                    if (result != null && RING_PORTRAIT_KEY.equals(chain.getArg(0))) {
                        try {
                            injectEvIntoPortraitRingData(factoryMethod, result);
                        } catch (Throwable t) {
                            log(Log.WARN, TAG, "failed to inject EV into Portrait ring list: " + t);
                        }
                    }
                    return result;
                });
                ringPortraitEvHooked = true;
                log(Log.INFO, TAG, stage + ": hooked " + className + "."
                        + factoryMethod.getName() + "(String) for Portrait camera ring EV");
                return;
            } catch (Throwable t) {
                log(Log.WARN, TAG, stage + ": failed to hook " + className + "."
                        + factoryMethod.getName() + "(String): " + t);
            }
        }
        log(Log.WARN, TAG, stage + ": ValueListDataFactory not found; Portrait camera ring EV skipped");
    }

    private static Method findValueListFactoryMethod(Class<?> factoryClass) {
        for (Method m : factoryClass.getDeclaredMethods()) {
            if (!Modifier.isStatic(m.getModifiers())) {
                continue;
            }
            Class<?>[] params = m.getParameterTypes();
            if (params.length != 1 || params[0] != String.class) {
                continue;
            }
            Class<?> ret = m.getReturnType();
            if (ret.isPrimitive() || ret == Object.class || ret == String.class) {
                continue;
            }
            int stringArrayFields = 0;
            for (Field f : ret.getDeclaredFields()) {
                if (!Modifier.isStatic(f.getModifiers()) && f.getType() == String[].class) {
                    stringArrayFields++;
                }
            }
            if (stringArrayFields >= 2) {
                return m;
            }
        }
        return null;
    }

    private void injectEvIntoPortraitRingData(Method factoryMethod, Object portraitData)
            throws Exception {
        Field[] pair = findEntriesAndValuesFields(portraitData);
        if (pair == null) {
            log(Log.WARN, TAG, "could not identify entries/entryValues fields on "
                    + portraitData.getClass().getName());
            return;
        }
        Field entriesField = pair[0];
        Field valuesField = pair[1];
        String[] entries = (String[]) entriesField.get(portraitData);
        String[] values = (String[]) valuesField.get(portraitData);
        if (entries == null || values == null || entries.length != values.length) {
            return;
        }
        for (String v : values) {
            if (ATTR_EV.equals(v)) {
                return;
            }
        }

        String evLabel = lookupLocalizedEvLabel(factoryMethod, entriesField, valuesField);
        if (evLabel == null) {
            evLabel = "EV";
        }

        int insertAt = values.length;
        for (int i = 0; i < values.length; i++) {
            if (ATTR_ZOOM_SEGMENT.equals(values[i])) {
                insertAt = i + 1;
                break;
            }
        }

        String[] newEntries = insertAt(entries, insertAt, evLabel);
        String[] newValues = insertAt(values, insertAt, ATTR_EV);
        entriesField.set(portraitData, newEntries);
        valuesField.set(portraitData, newValues);

        if (firstRingEvLogged.compareAndSet(false, true)) {
            log(Log.INFO, TAG, "added '" + evLabel + "' (" + ATTR_EV
                    + ") to Portrait camera ring options -> " + Arrays.toString(newValues));
        }
    }

    private static Field[] findEntriesAndValuesFields(Object data) throws IllegalAccessException {
        Field valuesField = null;
        Field entriesField = null;
        for (Field f : data.getClass().getDeclaredFields()) {
            if (Modifier.isStatic(f.getModifiers()) || f.getType() != String[].class) {
                continue;
            }
            f.setAccessible(true);
            String[] arr = (String[]) f.get(data);
            if (arr == null || arr.length == 0) {
                continue;
            }
            boolean looksLikeValues = false;
            for (String s : arr) {
                if (s != null && s.startsWith("attr_")) {
                    looksLikeValues = true;
                    break;
                }
            }
            if (looksLikeValues) {
                valuesField = f;
            } else if (entriesField == null) {
                entriesField = f;
            }
        }
        return (entriesField != null && valuesField != null)
                ? new Field[]{entriesField, valuesField}
                : null;
    }

    private static String lookupLocalizedEvLabel(
            Method factoryMethod, Field entriesField, Field valuesField) {
        try {
            factoryMethod.setAccessible(true);
            Object photoData = factoryMethod.invoke(null, RING_PHOTO_KEY);
            if (photoData == null) {
                return null;
            }
            String[] photoEntries = (String[]) entriesField.get(photoData);
            String[] photoValues = (String[]) valuesField.get(photoData);
            if (photoEntries == null || photoValues == null
                    || photoEntries.length != photoValues.length) {
                return null;
            }
            for (int i = 0; i < photoValues.length; i++) {
                if (ATTR_EV.equals(photoValues[i])) {
                    return photoEntries[i];
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static String[] insertAt(String[] src, int index, String item) {
        String[] dst = new String[src.length + 1];
        System.arraycopy(src, 0, dst, 0, index);
        dst[index] = item;
        System.arraycopy(src, index, dst, index + 1, src.length - index);
        return dst;
    }

    // ---- telling the user ---------------------------------------------------------------------
    // A module has no screen inside the camera, so a problem is shown as a toast the first time
    // the camera starts after a camera update, then not again for that camera version.

    private void scheduleNotice() {
        if (problems.isEmpty() || !noticeScheduled.compareAndSet(false, true)) {
            return;
        }
        var handler = new Handler(Looper.getMainLooper());
        handler.postDelayed(new Runnable() {
            private int attempts;

            @Override
            public void run() {
                try {
                    Application app = currentApplication();
                    if (app == null) {
                        if (++attempts < 8) {
                            handler.postDelayed(this, 1500);
                        }
                        return;
                    }
                    showNotice(app);
                } catch (Throwable t) {
                    log(Log.WARN, TAG, "could not show the notice: " + t);
                }
            }
        }, 3000);
    }

    private void showNotice(Application app) throws Exception {
        String version = app.getPackageManager().getPackageInfo(app.getPackageName(), 0)
                .versionName;
        StringBuilder text = new StringBuilder();
        for (String problem : problems) {
            text.append(text.length() == 0 ? "" : " ").append(problem);
        }
        String key = "notice_" + version + "_" + text.toString().hashCode();
        var prefs = app.getSharedPreferences(TAG, Application.MODE_PRIVATE);
        if (prefs.getBoolean(key, false)) {
            return;
        }
        prefs.edit().putBoolean(key, true).apply();
        Toast.makeText(app, TAG + " (camera " + version + "): " + text, Toast.LENGTH_LONG).show();
    }

    private static Application currentApplication() {
        try {
            return (Application) Class.forName("android.app.ActivityThread")
                    .getMethod("currentApplication").invoke(null);
        } catch (Throwable t) {
            return null;
        }
    }
}
