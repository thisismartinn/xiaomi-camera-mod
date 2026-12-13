package io.martin.hyperpalettemod;

import android.app.Application;
import android.content.ContentResolver;
import android.content.Context;
import android.graphics.Bitmap;
import android.media.Image;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Environment;
import android.os.FileObserver;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.View;
import android.widget.ImageView;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import io.github.libxposed.api.XposedModule;

// What this module does inside the Camera (com.android.camera 6.7.000500.0, read, not run).
//
// The Media Editor opens its Palette pad only for a photo that carries re-edit data: an "edit" item
// and a micamedit XMP marker in the HEIC. The 18 Pro camera writes them; the 17 Ultra camera does
// not. This adds them (see ReEditInjector) to each HEIC the camera saves, right after the file is
// written, with a neutral Palette: the 17 Ultra camera does not hand over the unfiltered picture, so
// the photo itself is the source and the pad starts at 0.
//
// Two ways in, because which save path a given photo takes was only read from the code: the two HEIC
// save methods are hooked, and a watcher on DCIM/Camera picks up any finished HEIC the hooks missed.
// A photo that already has the data is skipped, so both can run on the same file.
//
// Settings: the mode (off, photos taken with a filter, every HEIC) and the editor filter the data
// names. Both are read on every save.
final class CameraFeatures {
    private static final String TAG = "HyperPaletteMod";
    private static final String CAMERA_DIR = "DCIM/Camera";

    // The two places the camera writes a HEIC: the normal save (returns the MediaStore uri of the
    // finished file) and the parallel save (returns the file's bytes, or nothing when it wrote
    // through a file descriptor itself).
    private record SaveProfile(String name, String heifClass, String heifMethod,
                               String parallelClass, String parallelMethod) {
    }

    private static final SaveProfile[] SAVE_PROFILES = {
            // Camera 6.7: 6.7.000500.0
            new SaveProfile("6.7", "n7.f", "c", "W8.e", "e"),
    };

    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private final XposedModule module;
    private final Config config;
    private final ParamProbe probe;
    private volatile boolean hooked;
    private final AtomicInteger seen = new AtomicInteger();
    private final AtomicBoolean logged = new AtomicBoolean();
    private final AtomicInteger thumbLogs = new AtomicInteger();
    private volatile FileObserver watcher;   // kept: an unreferenced FileObserver is collected
    private volatile ScheduledExecutorService pool;
    private volatile WeakReference<ImageView> thumbViewRef = new WeakReference<>(null);
    private volatile Bitmap lastUiThumb;
    private volatile long lastUiThumbMs;
    private volatile long lastInPlaceThumbMs;

    CameraFeatures(XposedModule module, Config config) {
        this.module = module;
        this.config = config;
        this.probe = new ParamProbe(module, config);
    }

    void install(String stage, ClassLoader loader) {
        if (hooked) {
            return;
        }
        installWatcher();
        probe.install(loader);
        installWriterHook(loader);
        installThumbnailHook(loader);
        installQuickImageHook(loader);
        for (SaveProfile profile : SAVE_PROFILES) {
            int hooks = 0;
            try {
                Class<?> heif = Class.forName(profile.heifClass(), false, loader);
                Method write = null;
                for (Method m : heif.getDeclaredMethods()) {
                    if (m.getName().equals(profile.heifMethod()) && m.getReturnType() == Uri.class
                            && m.getParameterCount() > 0
                            && m.getParameterTypes()[0] == Image.class) {
                        write = m;
                    }
                }
                if (write == null) {
                    throw new NoSuchMethodException("HEIC writer in " + heif);
                }
                module.hook(write).intercept(chain -> {
                    Object result = chain.proceed();
                    if (seen.incrementAndGet() <= 8) {
                        module.log(Log.INFO, TAG, "normal HEIC save finished: " + result + ", mode="
                                + config.cameraMode());
                    }
                    if (result instanceof Uri uri && config.cameraMode() != Settings.MODE_OFF) {
                        try {
                            addToUri(uri);
                        } catch (Throwable t) {
                            module.log(Log.WARN, TAG, "re-edit data not added to " + uri + ": " + t);
                        }
                    }
                    return result;
                });
                hooks++;
            } catch (Throwable t) {
                module.log(Log.WARN, TAG, "cannot hook the normal HEIC save (layout "
                        + profile.name() + "): " + t);
            }
            try {
                Class<?> parallel = Class.forName(profile.parallelClass(), false, loader);
                Method write = null;
                for (Method m : parallel.getDeclaredMethods()) {
                    Class<?>[] types = m.getParameterTypes();
                    if (m.getName().equals(profile.parallelMethod())
                            && m.getReturnType() == byte[].class && types.length == 6
                            && types[2] == byte[].class) {
                        write = m;
                    }
                }
                if (write == null) {
                    throw new NoSuchMethodException("parallel HEIC writer in " + parallel);
                }
                module.hook(write).intercept(chain -> {
                    Object result = chain.proceed();
                    int mode = config.cameraMode();
                    if (seen.incrementAndGet() <= 8) {
                        module.log(Log.INFO, TAG, "parallel HEIC save finished: "
                                + (result instanceof byte[] b ? b.length + " bytes" : result)
                                + ", mode=" + mode);
                    }
                    if (mode != Settings.MODE_OFF && result instanceof byte[] bytes
                            && bytes.length > 0) {
                        try {
                            byte[] injected = addToBytes(bytes, mode, "parallel save");
                            if (injected != null) {
                                return injected;
                            }
                        } catch (Throwable t) {
                            module.log(Log.WARN, TAG, "re-edit data not added (parallel save): " + t);
                        }
                    }
                    return result;
                });
                hooks++;
            } catch (Throwable t) {
                module.log(Log.WARN, TAG, "cannot hook the parallel HEIC save (layout "
                        + profile.name() + "): " + t);
            }
            if (hooks > 0) {
                hooked = true;
                module.log(Log.INFO, TAG, "hooked " + hooks + " HEIC save path(s) (layout "
                        + profile.name() + "; mode " + config.cameraMode() + ")");
                return;
            }
        }
    }

    // Intercepts TaskDataStorageWriter.writeTo(OutputStream) (v7.j.b in Camera 6.7.000500.0) so
    // the filtered + re-edit HEIC is written to disk on the very first save—before Camera or
    // Gallery ever reads or caches an unfiltered thumbnail or full-screen preview.
    // Camera's Storage class: n7.M in 6.7.000500, n7.K in 6.7.000710 (n7.M is another class there).
    private static Method storageMethod(ClassLoader loader, String name, Class<?>... types)
            throws NoSuchMethodException {
        for (String cn : new String[]{"n7.M", "n7.K"}) {
            try {
                return Class.forName(cn, false, loader).getDeclaredMethod(name, types);
            } catch (ClassNotFoundException | NoSuchMethodException ignored) {
            }
        }
        throw new NoSuchMethodException("Storage." + name);
    }

    private void installWriterHook(ClassLoader loader) {
        try {
            Method writeTo = null;
            for (String cn : new String[]{"v7.j", "Hw.o"}) {   // 6.7.000500 / 6.7.000710
                try {
                    for (Method m : Class.forName(cn, false, loader).getDeclaredMethods()) {
                        Class<?>[] pt = m.getParameterTypes();
                        if (!Modifier.isStatic(m.getModifiers()) && pt.length == 1
                                && pt[0] == OutputStream.class) {
                            writeTo = m;
                        }
                    }
                } catch (ClassNotFoundException ignored) {
                }
                if (writeTo != null) {
                    break;
                }
            }
            if (writeTo == null) {
                throw new NoSuchMethodException("TaskDataStorageWriter.writeTo(OutputStream)");
            }
            module.hook(writeTo).intercept(chain -> {
                int mode = config.cameraMode();
                Object arg0 = chain.getArg(0);
                if (mode == Settings.MODE_OFF || !(arg0 instanceof OutputStream realOut)) {
                    return chain.proceed();
                }
                ByteArrayOutputStream buf = new ByteArrayOutputStream(4 * 1024 * 1024);
                Object result = chain.proceed(new Object[]{buf});
                byte[] orig = buf.toByteArray();
                byte[] outBytes = orig;
                if (orig.length > 0) {
                    try {
                        byte[] injected = addToBytes(orig, mode, "writer v7.j.b");
                        if (injected != null) {
                            outBytes = injected;
                        }
                    } catch (Throwable t) {
                        module.log(Log.WARN, TAG, "writer hook failed, saving original: " + t);
                    }
                }
                realOut.write(outBytes);
                return result;
            });
            module.log(Log.INFO, TAG, "hooked TaskDataStorageWriter (v7.j.b)");
        } catch (Throwable t) {
            module.log(Log.WARN, TAG, "cannot hook TaskDataStorageWriter (v7.j.b): " + t);
        }
        try {
            Method openOut = storageMethod(loader, "x", String.class, Context.class, Uri.class);
            module.hook(openOut).intercept(chain -> {
                Object result = chain.proceed();
                int mode = config.cameraMode();
                Object pathObj = chain.getArg(0);
                if (mode != Settings.MODE_OFF && result instanceof OutputStream realOut
                        && pathObj instanceof String path
                        && path.toLowerCase(Locale.ROOT).endsWith(".heic")
                        && !path.toLowerCase(Locale.ROOT).contains("/thumbnails/")) {
                    return new BufferedHeicOutputStream(realOut, mode, path);
                }
                return result;
            });
            module.log(Log.INFO, TAG, "hooked Storage.openOutputStream (n7.M.x)");
        } catch (Throwable t) {
            module.log(Log.WARN, TAG, "cannot hook Storage.openOutputStream (n7.M.x): " + t);
        }
        try {
            Method writeBuf = storageMethod(loader, "B", String.class, ByteBuffer.class);
            // Storage.B writes the quick-view JPEG Gallery shows first (called from v7.g.i with
            // the camera's unfiltered quick image). Filter it, keeping its headers.
            module.hook(writeBuf).intercept(chain -> {
                try {
                    Object pathObj = chain.getArg(0);
                    Object bufObj = chain.getArg(1);
                    if (config.cameraMode() != Settings.MODE_OFF && config.cameraJavaFilter()
                            && bufObj instanceof ByteBuffer bb) {
                        ByteBuffer dup = bb.duplicate();
                        dup.rewind();
                        byte[] orig = new byte[dup.remaining()];
                        dup.get(orig);
                        ParamProbe.CaptureStyle style = probe.peekStyle(3000);
                        boolean log = quickLogs.incrementAndGet() <= 24;
                        if (ReEditInjector.isJpeg(orig) && style != null
                                && style.candyParam() != null) {
                            byte[] filtered = OuterRenderer.filterRawJpeg(module,
                                    probe.cameraLoader(), orig, style);
                            if (log) {
                                module.log(Log.INFO, TAG, "quick-view file filtered (" + pathObj
                                        + "): " + orig.length + " -> "
                                        + (filtered != null ? filtered.length : -1) + " bytes");
                            }
                            if (filtered != null) {
                                return chain.proceed(new Object[]{pathObj,
                                        ByteBuffer.wrap(filtered)});
                            }
                        } else if (log) {
                            module.log(Log.INFO, TAG, "quick-view file left as it is (" + pathObj
                                    + ", " + orig.length + " bytes, jpeg="
                                    + ReEditInjector.isJpeg(orig) + ", style=" + (style != null)
                                    + ")");
                        }
                    }
                } catch (Throwable t) {
                    module.log(Log.WARN, TAG, "quick-view filter failed: " + t);
                }
                return chain.proceed();
            });
            module.log(Log.INFO, TAG, "hooked Storage.writeByteBuffer (n7.M.B)");
        } catch (Throwable t) {
            module.log(Log.WARN, TAG, "cannot hook Storage.writeByteBuffer (n7.M.B): " + t);
        }
        try {
            Method saveJ = null;
            for (String cn : new String[]{"n7.M", "n7.K"}) {
                try {
                    for (Method m : Class.forName(cn, false, loader).getDeclaredMethods()) {
                        Class<?>[] p = m.getParameterTypes();
                        if (m.getName().equals("J") && p.length == 9 && p[3] == ByteBuffer.class) {
                            saveJ = m;
                        }
                    }
                } catch (ClassNotFoundException ignored) {
                }
            }
            if (saveJ == null) {
                throw new NoSuchMethodException("n7.M.J(..., ByteBuffer, ...)");
            }
            module.hook(saveJ).intercept(chain -> {
                int mode = config.cameraMode();
                Object bufObj = chain.getArg(3);
                if (mode != Settings.MODE_OFF && bufObj instanceof ByteBuffer bb) {
                    ByteBuffer dup = bb.duplicate();
                    byte[] orig = new byte[dup.remaining()];
                    dup.get(orig);
                    if (ReEditInjector.isSupportedImage(orig)) {
                        try {
                            byte[] injected = addToBytes(orig, mode, "Storage.J");
                            if (injected != null) {
                                Object[] args = new Object[9];
                                for (int i = 0; i < 9; i++) {
                                    args[i] = chain.getArg(i);
                                }
                                args[3] = ByteBuffer.wrap(injected);
                                return chain.proceed(args);
                            }
                        } catch (Throwable t) {
                            module.log(Log.WARN, TAG, "Storage.J hook failed, saving original: "
                                    + t);
                        }
                    }
                }
                return chain.proceed();
            });
            module.log(Log.INFO, TAG, "hooked Storage.J (n7.M.J ByteBuffer save)");
        } catch (Throwable t) {
            module.log(Log.WARN, TAG, "cannot hook Storage.J (n7.M.J): " + t);
        }
    }

    // Hooks FragmentBottomAction.updateThumbnail (A4.v1.v0 in Camera 6.7.000500.0) so Camera's
    // round thumbnail circle shows our CandySDK-rendered filtered thumbnail right after shutter.
    private void installThumbnailHook(ClassLoader loader) {
        try {
            Class<?> fragClass = null;
            Method updateThumb = null;
            for (String cn : new String[]{"A4.v1", "A4.q1"}) {   // 6.7.000500 / 6.7.000710
                try {
                    Class<?> c = Class.forName(cn, false, loader);
                    for (Method m : c.getDeclaredMethods()) {
                        Class<?>[] p = m.getParameterTypes();
                        if (m.getName().equals("v0") && p.length == 4
                                && p[1] == boolean.class && p[2] == int.class
                                && p[3] == boolean.class) {
                            updateThumb = m;
                            fragClass = c;
                        }
                    }
                } catch (ClassNotFoundException ignored) {
                }
                if (updateThumb != null) {
                    break;
                }
            }
            if (updateThumb == null) {
                throw new NoSuchMethodException("A4.v1.v0(F1.i4, boolean, int, boolean)");
            }
            Field imageField = fragClass.getDeclaredField("j");
            imageField.setAccessible(true);
            Field bmpField = updateThumb.getParameterTypes()[0].getDeclaredField("b");
            bmpField.setAccessible(true);
            module.hook(updateThumb).intercept(chain -> {
                ImageView iv = null;
                try {
                    Object self = chain.getThisObject();
                    if (self != null && imageField.get(self) instanceof ImageView v) {
                        iv = v;
                        thumbViewRef = new WeakReference<>(v);
                    }
                } catch (Throwable ignored) {
                }
                Object thumb = chain.getArg(0);
                boolean transition = Boolean.TRUE.equals(chain.getArg(1));
                boolean filteredInPlace = false;
                boolean swapped = false;
                boolean hadStyle = false;
                if (thumb != null && config.cameraMode() != Settings.MODE_OFF
                        && config.cameraJavaFilter()) {
                    ParamProbe.CaptureStyle style = probe.consumeThumbStyle(5000);
                    hadStyle = style != null && style.candyParam() != null;
                    if (hadStyle) {
                        try {
                            Object bObj = bmpField.get(thumb);
                            if (bObj instanceof Bitmap src && !src.isRecycled()) {
                                Bitmap filtered = OuterRenderer.filterBitmap(module,
                                        probe.cameraLoader(), src, style);
                                if (filtered != null) {
                                    bmpField.set(thumb, filtered);
                                    filteredInPlace = true;
                                    lastUiThumb = filtered;
                                    lastUiThumbMs = System.currentTimeMillis();
                                    lastInPlaceThumbMs = lastUiThumbMs;
                                }
                            }
                        } catch (Throwable ignored) {
                        }
                    } else {
                        Bitmap override = lastUiThumb;
                        boolean fresh = override != null && !override.isRecycled()
                                && (System.currentTimeMillis() - lastUiThumbMs) < 1500;
                        if (fresh) {
                            try {
                                bmpField.set(thumb, override);
                                swapped = true;
                            } catch (Throwable ignored) {
                            }
                        }
                    }
                }
                if (thumbLogs.incrementAndGet() <= 12) {
                    module.log(Log.INFO, TAG, "thumb v0: thumb=" + (thumb != null)
                            + ", transition=" + transition
                            + ", hadStyle=" + hadStyle
                            + ", filteredInPlace=" + filteredInPlace
                            + ", swapped=" + swapped + ", iv=" + (iv != null));
                }
                return chain.proceed();
            });
            module.log(Log.INFO, TAG, "hooked FragmentBottomAction.updateThumbnail (A4.v1.v0)");
        } catch (Throwable t) {
            module.log(Log.WARN, TAG, "cannot hook FragmentBottomAction.updateThumbnail (A4.v1.v0): "
                    + t);
        }
    }

    // The quick image Camera writes right after the shutter (v7.g.saveToHeic in 6.7.000710): a
    // HEIC encoded from a bitmap, padded to a fixed size and later replaced by the real photo. In
    // stock Camera the HAL has already filtered it; here it arrives unfiltered, and Gallery shows
    // it when the thumbnail is tapped early. The bitmap is filtered on its way into the HEIC
    // encoder (Im.d.e(Bitmap)), only while v7.g.j is running on that thread.
    private final ThreadLocal<Boolean> inQuickSave = new ThreadLocal<>();

    private void installQuickImageHook(ClassLoader loader) {
        try {
            Method save = null;
            for (Method m : Class.forName("v7.g", false, loader).getDeclaredMethods()) {
                Class<?>[] p = m.getParameterTypes();
                if (p.length == 2 && p[1] == java.io.FileDescriptor.class) {
                    save = m;
                }
            }
            Method addBitmap = Class.forName("Im.d", false, loader)
                    .getDeclaredMethod("e", Bitmap.class);
            if (save == null) {
                throw new NoSuchMethodException("v7.g.j(task, FileDescriptor)");
            }
            module.hook(save).intercept(chain -> {
                inQuickSave.set(Boolean.TRUE);
                try {
                    return chain.proceed();
                } finally {
                    inQuickSave.remove();
                }
            });
            module.hook(addBitmap).intercept(chain -> {
                Bitmap replaced = null;
                try {
                    if (Boolean.TRUE.equals(inQuickSave.get())
                            && config.cameraMode() != Settings.MODE_OFF
                            && config.cameraJavaFilter()
                            && chain.getArg(0) instanceof Bitmap src && !src.isRecycled()) {
                        ParamProbe.CaptureStyle style = probe.peekStyle(3000);
                        boolean log = quickLogs.incrementAndGet() <= 12;
                        if (style != null && style.candyParam() != null) {
                            long t0 = System.currentTimeMillis();
                            replaced = OuterRenderer.filterBitmap(module, probe.cameraLoader(),
                                    src, style);
                            if (log) {
                                module.log(Log.INFO, TAG, "quick image filtered: " + src.getWidth()
                                        + "x" + src.getHeight() + " ok=" + (replaced != null)
                                        + " in " + (System.currentTimeMillis() - t0) + " ms");
                            }
                        } else if (log) {
                            module.log(Log.INFO, TAG, "quick image left as it is: no style yet");
                        }
                    }
                } catch (Throwable t) {
                    module.log(Log.WARN, TAG, "quick image filter failed: " + t);
                }
                if (replaced == null) {
                    return chain.proceed();
                }
                try {
                    return chain.proceed(new Object[]{replaced});
                } finally {
                    replaced.recycle();
                }
            });
            // The Exif item of the quick image carries the camera's unfiltered thumbnail (and
            // Xiaomi's XMTH quick-view JPEG): Gallery paints those first, then fades to the image.
            Method addExif = Class.forName("Im.i", false, loader)
                    .getDeclaredMethod("a", int.class, byte[].class);
            module.hook(addExif).intercept(chain -> {
                try {
                    if (Boolean.TRUE.equals(inQuickSave.get())
                            && config.cameraMode() != Settings.MODE_OFF
                            && config.cameraJavaFilter()
                            && chain.getArg(1) instanceof byte[] exif && exif.length > 8) {
                        byte[] cleaned = stripQuickExif(filterExifThumbnail(exif));
                        module.log(Log.INFO, TAG, "quick image exif: " + exif.length + " -> "
                                + (cleaned != null ? cleaned.length : -1) + " bytes, head="
                                + java.util.HexFormat.of().formatHex(exif, 0, 8));
                        if (cleaned != null) {
                            return chain.proceed(new Object[]{cleaned.length, cleaned});
                        }
                    }
                } catch (Throwable t) {
                    module.log(Log.WARN, TAG, "quick image exif cleanup failed: " + t);
                }
                return chain.proceed();
            });
            module.log(Log.INFO, TAG, "hooked the quick image save (v7.g + Im.d.e + Im.i.a)");
        } catch (Throwable t) {
            module.log(Log.WARN, TAG, "cannot hook the quick image save: " + t);
        }
    }

    private final AtomicInteger quickLogs = new AtomicInteger();

    // The quick image's Exif carries a small JPEG thumbnail of the unfiltered shot, which Gallery
    // paints before it decodes the image. Replace it, byte for byte the same length, with the
    // filtered thumbnail (re-encoded to fit, zero padded).
    private byte[] filterExifThumbnail(byte[] exif) {
        try {
            ParamProbe.CaptureStyle style = probe.peekStyle(3000);
            if (style == null || style.candyParam() == null) {
                return exif;
            }
            int soi = -1;
            for (int i = 8; i + 3 < exif.length; i++) {
                if ((exif[i] & 0xFF) == 0xFF && (exif[i + 1] & 0xFF) == 0xD8
                        && (exif[i + 2] & 0xFF) == 0xFF) {
                    soi = i;
                    break;
                }
            }
            if (soi < 0) {
                return exif;
            }
            int eoi = -1;
            for (int i = soi + 2; i + 1 < exif.length; i++) {
                if ((exif[i] & 0xFF) == 0xFF && (exif[i + 1] & 0xFF) == 0xD9) {
                    eoi = i + 2;
                    break;
                }
            }
            if (eoi < 0) {
                return exif;
            }
            int room = eoi - soi;
            Bitmap thumb = android.graphics.BitmapFactory.decodeByteArray(exif, soi, room);
            if (thumb == null) {
                return exif;
            }
            Bitmap filtered = OuterRenderer.filterBitmap(module, probe.cameraLoader(), thumb,
                    style);
            thumb.recycle();
            if (filtered == null) {
                return exif;
            }
            byte[] best = null;
            for (int q = 92; q >= 40 && best == null; q -= 8) {
                ByteArrayOutputStream jpg = new ByteArrayOutputStream(room);
                filtered.compress(Bitmap.CompressFormat.JPEG, q, jpg);
                if (jpg.size() <= room) {
                    best = jpg.toByteArray();
                }
            }
            filtered.recycle();
            if (best == null) {
                return exif;
            }
            byte[] out = Arrays.copyOf(exif, exif.length);
            System.arraycopy(best, 0, out, soi, best.length);
            Arrays.fill(out, soi + best.length, eoi, (byte) 0);
            module.log(Log.INFO, TAG, "quick image exif thumbnail filtered: " + room + " -> "
                    + best.length + " bytes (padded)");
            return out;
        } catch (Throwable t) {
            module.log(Log.WARN, TAG, "exif thumbnail filter failed: " + t);
            return exif;
        }
    }

    // The Exif item of the quick image: "Exif" + JPEG segments (APP1 Exif with the camera's
    // unfiltered IFD1 thumbnail, APP2 "XMTH" quick-view JPEG). Returns it without those, or null
    // when it is not in that layout.
    private static byte[] stripQuickExif(byte[] exif) {
        if (exif.length < 12 || (exif[4] & 0xFF) != 0xFF) {
            return null;
        }
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(exif.length);
        out.write(exif, 0, 4);
        int pos = 4;
        boolean changed = false;
        while (pos + 4 <= exif.length && (exif[pos] & 0xFF) == 0xFF) {
            int marker = exif[pos + 1] & 0xFF;
            int len = ((exif[pos + 2] & 0xFF) << 8) | (exif[pos + 3] & 0xFF);
            int end = pos + 2 + len;
            if (marker == 0xDA || len < 2 || end > exif.length) {
                break;
            }
            byte[] seg = Arrays.copyOfRange(exif, pos, end);
            boolean drop = false;
            if (marker == 0xE2 && seg.length >= 8 && seg[4] == 'X' && seg[5] == 'M'
                    && seg[6] == 'T' && seg[7] == 'H') {
                drop = true;
            } else if (marker == 0xE1 && seg.length > 20 && seg[4] == 'E' && seg[5] == 'x') {
                int t = 10;   // TIFF header: marker(2) + length(2) + "Exif\0\0"(6)
                boolean be = seg[t] == 'M';
                if ((be || seg[t] == 'I') && t + 8 <= seg.length) {
                    int ifd0 = t + u32(seg, t + 4, be);
                    if (ifd0 > 0 && ifd0 + 2 <= seg.length) {
                        int n = u16(seg, ifd0, be);
                        int next = ifd0 + 2 + n * 12;
                        if (next + 4 <= seg.length && u32(seg, next, be) != 0) {
                            seg[next] = seg[next + 1] = seg[next + 2] = seg[next + 3] = 0;
                            changed = true;
                        }
                    }
                }
            }
            if (drop) {
                changed = true;
            } else {
                out.write(seg, 0, seg.length);
            }
            pos = end;
        }
        out.write(exif, pos, exif.length - pos);
        return changed ? out.toByteArray() : exif;
    }

    private static int u16(byte[] b, int at, boolean be) {
        return be ? ((b[at] & 0xFF) << 8) | (b[at + 1] & 0xFF)
                : ((b[at + 1] & 0xFF) << 8) | (b[at] & 0xFF);
    }

    private static int u32(byte[] b, int at, boolean be) {
        return be ? (u16(b, at, true) << 16) | u16(b, at + 2, true)
                : (u16(b, at + 2, false) << 16) | u16(b, at, false);
    }

    private void pushUiThumb(Bitmap uiThumb) {
        if (uiThumb == null || uiThumb.isRecycled()) {
            return;
        }
        long now = System.currentTimeMillis();
        lastUiThumb = uiThumb;
        lastUiThumbMs = now;
        if (now - lastInPlaceThumbMs < 3000) {
            return;
        }
        MAIN.post(() -> {
            ImageView iv = thumbViewRef.get();
            if (iv != null && !uiThumb.isRecycled()) {
                iv.setImageBitmap(uiThumb);
                iv.setVisibility(View.VISIBLE);
            }
        });
    }

    private final class BufferedHeicOutputStream extends OutputStream {
        private final OutputStream delegate;
        private final int mode;
        private final String path;
        private final ByteArrayOutputStream buffer = new ByteArrayOutputStream(4 * 1024 * 1024);
        private boolean closed;

        BufferedHeicOutputStream(OutputStream delegate, int mode, String path) {
            this.delegate = delegate;
            this.mode = mode;
            this.path = path;
        }

        @Override
        public void write(int b) {
            buffer.write(b);
        }

        @Override
        public void write(byte[] b, int off, int len) {
            buffer.write(b, off, len);
        }

        @Override
        public void close() throws IOException {
            if (closed) {
                return;
            }
            closed = true;
            try {
                byte[] orig = buffer.toByteArray();
                byte[] outBytes = orig;
                if (orig.length > 0) {
                    try {
                        byte[] injected = addToBytes(orig, mode, "Storage.x (" + path + ")");
                        if (injected != null) {
                            outBytes = injected;
                        }
                    } catch (Throwable t) {
                        module.log(Log.WARN, TAG, "Storage.x hook failed, saving original: " + t);
                    }
                }
                delegate.write(outBytes);
                delegate.flush();
            } finally {
                delegate.close();
            }
        }
    }

    // The finished file is read back through its MediaStore uri and, when data was added, written
    // over itself. If the write fails the original bytes are written back.
    private void addToUri(Uri uri) throws IOException {
        Application app = currentApplication();
        if (app == null) {
            return;
        }
        ContentResolver resolver = app.getContentResolver();
        byte[] file;
        try (InputStream in = resolver.openInputStream(uri)) {
            if (in == null) {
                return;
            }
            file = in.readAllBytes();
        }
        byte[] injected = addToBytes(file, config.cameraMode(), "normal save");
        if (injected == null) {
            return;
        }
        try (OutputStream out = resolver.openOutputStream(uri, "wt")) {
            if (out == null) {
                return;
            }
            out.write(injected);
            out.flush();
        } catch (IOException | RuntimeException e) {
            module.log(Log.ERROR, TAG, "writing the photo failed, putting the original back: " + e);
            try (OutputStream out = resolver.openOutputStream(uri, "wt")) {
                if (out != null) {
                    out.write(file);
                }
            }
            throw new IOException("write failed", e);
        }
        refreshMedia(resolver, uri, app);
    }

    // The camera has already told MediaStore about the unfiltered file: the changed size and
    // time must be announced, or Gallery and the camera thumbnail keep showing the old picture
    // until they are restarted.
    private void refreshMedia(ContentResolver resolver, Uri uri, Application app) {
        try {
            String path = null;
            try (android.database.Cursor c = resolver.query(uri,
                    new String[]{android.provider.MediaStore.MediaColumns.DATA}, null, null, null)) {
                if (c != null && c.moveToFirst()) {
                    path = c.getString(0);
                }
            }
            if (path != null) {
                //noinspection ResultOfMethodCallIgnored
                new File(path).setLastModified(System.currentTimeMillis());
                MediaScannerConnection.scanFile(app, new String[]{path}, null,
                        (p, u) -> resolver.notifyChange(u != null ? u : uri, null));
            } else {
                resolver.notifyChange(uri, null);
            }
            module.log(Log.INFO, TAG, "media refreshed after write-back: " + uri);
        } catch (Throwable t) {
            module.log(Log.WARN, TAG, "media refresh failed: " + t);
        }
    }

    private static boolean isSupportedPhotoName(String name) {
        if (name == null) {
            return false;
        }
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.contains("/thumbnails/")) {
            return false;
        }
        return lower.endsWith(".heic") || lower.endsWith(".jpg") || lower.endsWith(".jpeg");
    }

    // The photo with the data added, or null when it is not to be changed.
    private byte[] addToBytes(byte[] file, int mode, String path) {
        boolean jpeg = ReEditInjector.isJpeg(file);
        if (!jpeg && !ReEditInjector.isHeic(file)) {
            return null;
        }
        if (ReEditInjector.hasEdit(file)) {
            if (seen.get() <= 8) {
                module.log(Log.INFO, TAG, "re-edit data already in the photo (" + path + ")");
            }
            return null;
        }
        int cameraFilter = ReEditInjector.cameraFilterId(file);
        if (mode == Settings.MODE_FILTERED
                && (cameraFilter < 0 || cameraFilter == ReEditInjector.FILTER_STANDARD)) {
            lastUiThumb = null;
            lastUiThumbMs = 0;
            if (seen.get() <= 8) {
                module.log(Log.INFO, TAG, "re-edit data skipped on the " + path + ": no filter in "
                        + "this photo (camera filter id " + cameraFilter + ")");
            }
            return null;
        }
        ParamProbe.CaptureStyle style = probe.styleFor(cameraFilter);
        int learned = style != null ? style.editorFilterId() : -1;
        int filter = learned > 0 ? learned
                : (cameraFilter == ReEditInjector.CAMERA_CHROME ? ReEditInjector.EDITOR_CHROME
                : config.cameraFilter());
        boolean nativeStyle = learned > 0 || cameraFilter == ReEditInjector.CAMERA_CHROME;
        boolean useLive = config.cameraJavaFilter() && style != null
                && (style.styleAdjust() != null || style.candyParam() != null);
        int progress = useLive ? style.degree() : 0;
        String styleAdjust = useLive ? style.styleAdjust() : null;
        try {
            byte[] outer = file;
            byte[] extraExif = null;
            byte[] thumbJpeg = null;
            boolean outerRendered = false;
            if (useLive && style.candyParam() != null) {
                OuterRenderer.Result rendered = jpeg
                        ? OuterRenderer.renderJpeg(module, probe.cameraLoader(), file, style, path)
                        : OuterRenderer.render(module, currentApplication(),
                        probe.cameraLoader(), file, style, path);
                if (rendered != null) {
                    outer = rendered.heic();
                    thumbJpeg = rendered.thumbJpeg();
                    if (!jpeg) {
                        extraExif = ReEditInjector.stripExifThumbnail(
                                ReEditInjector.extractExif(file), thumbJpeg);
                    }
                    pushUiThumb(rendered.uiThumb());
                    outerRendered = true;
                }
            }
            final ParamProbe.CaptureStyle rawStyle = outerRendered ? style : null;
            byte[] injected = jpeg
                    ? ReEditInjector.injectJpeg(outer, file, thumbJpeg, filter, progress,
                    nativeStyle, styleAdjust, rawStyle == null ? null
                            : raw -> OuterRenderer.filterRawJpeg(module, probe.cameraLoader(),
                            raw, rawStyle))
                    : ReEditInjector.inject(outer, file, extraExif, filter, progress,
                    nativeStyle, styleAdjust);
            if (injected != null && logged.compareAndSet(false, true)) {
                module.log(Log.INFO, TAG, "added re-edit data on the " + path + " (fmt="
                        + (jpeg ? "jpeg" : "heic") + ", camera filter "
                        + cameraFilter + ", editor filter " + filter + ", native=" + nativeStyle
                        + ", outerRendered=" + outerRendered
                        + ", liveStyle=" + (styleAdjust != null ? styleAdjust : "neutral")
                        + ", +" + (injected.length - file.length)
                        + " bytes); logging the first photo only");
            }
            if (injected == null && seen.get() <= 8) {
                module.log(Log.INFO, TAG, "re-edit data already in the photo (" + path + ")");
            }
            return injected;
        } catch (IOException e) {
            module.log(Log.WARN, TAG, "photo left as it was (" + path + "): " + e.getMessage());
            return null;
        }
    }

    // ---- the watcher: any finished HEIC/JPEG in DCIM/Camera ------------------------------------

    private synchronized void installWatcher() {
        if (watcher != null) {
            return;
        }
        try {
            File dir = new File(Environment.getExternalStorageDirectory(), CAMERA_DIR);
            if (!dir.isDirectory()) {
                module.log(Log.WARN, TAG, "no " + dir + ", the DCIM/Camera watcher is off");
                return;
            }
            ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "HyperPaletteMod-reedit");
                t.setDaemon(true);
                return t;
            });
            @SuppressWarnings("deprecation")
            FileObserver observer = new FileObserver(dir.getPath(),
                    FileObserver.MOVED_TO | FileObserver.CLOSE_WRITE) {
                @Override
                public void onEvent(int event, String name) {
                    if (isSupportedPhotoName(name)) {
                        File file = new File(dir, name);
                        executor.schedule(() -> addToFile(file), 2500, TimeUnit.MILLISECONDS);
                    }
                }
            };
            observer.startWatching();
            pool = executor;
            watcher = observer;
            module.log(Log.INFO, TAG, "watching " + dir + " for finished HEIC/JPEG photos");
        } catch (Throwable t) {
            module.log(Log.WARN, TAG, "cannot watch DCIM/Camera: " + t);
        }
    }

    // A finished file, shortly after its last event: wait until its size is steady, add the
    // data, write it back (the original bytes go back if that fails) and let the media scanner
    // refresh the file's size and thumbnail.
    private void addToFile(File file) {
        try {
            int mode = config.cameraMode();
            module.log(Log.INFO, TAG, "file watcher: " + file.getName() + " camera_mode=" + mode);
            if (mode == Settings.MODE_OFF || !file.isFile()) {
                return;
            }
            // The camera first writes a fixed-size 30 MiB placeholder holding a 12 MP quick
            // image, then replaces it with the real photo (see the log of 0.4.8). Wait until
            // the size and time stay the same over about a second, and skip a file whose size is
            // a whole number of MiB from 16 MiB up: the real photo's event comes back here.
            long length = file.length();
            long stamp = file.lastModified();
            for (int i = 0; i < 3; i++) {
                Thread.sleep(350);
                if (file.length() != length || file.lastModified() != stamp) {
                    return;   // still being written; its next event comes back here
                }
            }
            if (length < 1024 || (length >= (16L << 20) && (length & ((1L << 20) - 1)) == 0)) {
                module.log(Log.INFO, TAG, "skipping " + file.getName() + " (" + length
                        + " bytes): a placeholder or unfinished file");
                return;
            }
            byte[] bytes = Files.readAllBytes(file.toPath());
            byte[] injected = addToBytes(bytes, mode, "file watcher (" + file.getName() + ")");
            if (injected == null) {
                return;
            }
            if (file.length() != length || file.lastModified() != stamp) {
                module.log(Log.INFO, TAG, "not writing " + file.getName()
                        + ": the camera changed it while it was rendered");
                return;
            }
            try (FileOutputStream out = new FileOutputStream(file)) {
                out.write(injected);
                out.getFD().sync();
            } catch (IOException | RuntimeException e) {
                module.log(Log.ERROR, TAG, "writing " + file + " failed, putting the original back: "
                        + e);
                try (FileOutputStream out = new FileOutputStream(file)) {
                    out.write(bytes);
                    out.getFD().sync();
                }
                return;
            }
            //noinspection ResultOfMethodCallIgnored
            file.setLastModified(System.currentTimeMillis());
            Application app = currentApplication();
            if (app != null) {
                MediaScannerConnection.scanFile(app, new String[]{file.getPath()}, null, null);
            }
        } catch (Throwable t) {
            module.log(Log.WARN, TAG, "re-edit data not added to " + file + ": " + t);
        }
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
