package com.saatiril.andro.camera;

import android.hardware.usb.UsbDevice;

import com.example.camera.SonyUsbPtpController;
import com.example.data.model.CameraExposureInfo;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.List;

import kotlin.coroutines.Continuation;
import kotlin.jvm.functions.Function1;
import kotlin.jvm.functions.Function2;
import kotlinx.coroutines.CoroutineScope;
import kotlinx.coroutines.flow.SharedFlow;
import kotlinx.coroutines.flow.StateFlow;

/**
 * JAVA bridge to AlphaBooth's verbatim Sony USB engine.
 *
 * WHY JAVA: the AlphaBooth classes were compiled by a newer Kotlin than the
 * one building this app. Calling its suspend functions directly from Kotlin
 * requires reading Kotlin @Metadata — which an older compiler may refuse.
 * Java sees plain JVM methods and does not care about metadata at all.
 *
 * The three Kotlin-mangled method names (openAndConnect-BWLJW6A,
 * capturePhotoBytes-gIAlu-s, downloadPendingPhysicalPhoto-gIAlu-s) contain
 * hyphens, so they cannot be written as Java identifiers either — those are
 * invoked via reflection (by exact name + parameter types). Everything else
 * is a direct Java call. No camera logic lives here whatsoever.
 */
public final class AlphaBoothBridge {

    private AlphaBoothBridge() {}

    // ── Construction ────────────────────────────────────────────────────────

    public static SonyUsbPtpController createController(android.content.Context context) {
        return new SonyUsbPtpController(context);
    }

    // ── Clean (non-mangled) API — direct Java calls ─────────────────────────

    public static StateFlow<android.graphics.Bitmap> getLiveFrame(SonyUsbPtpController c) {
        return c.getLiveFrame();
    }

    public static StateFlow<CameraExposureInfo> getExposure(SonyUsbPtpController c) {
        return c.getExposure();
    }

    public static StateFlow<Boolean> isStreaming(SonyUsbPtpController c) {
        return c.isStreaming();
    }

    public static SharedFlow<?> getPhysicalShutterEvents(SonyUsbPtpController c) {
        return c.getPhysicalShutterEvents();
    }

    public static StateFlow<?> getDetectedDevices(SonyUsbPtpController c) {
        return c.getDetectedDevices();
    }

    public static UsbDevice findBestCameraDevice(SonyUsbPtpController c, String preferredDeviceName) {
        return c.findBestCameraDevice(preferredDeviceName);
    }

    public static boolean hasPermission(SonyUsbPtpController c, UsbDevice device) {
        return c.hasPermission(device);
    }

    public static void requestPermission(SonyUsbPtpController c, UsbDevice device) {
        c.requestPermission(device);
    }

    public static List<?> scanDevices(SonyUsbPtpController c) {
        return c.scanDevices();
    }

    public static void registerReceiver(
            SonyUsbPtpController c,
            Function2<UsbDevice, Boolean, kotlin.Unit> onPermission,
            Function1<UsbDevice, kotlin.Unit> onDetached) {
        c.registerReceiver(onPermission, onDetached);
    }

    public static void unregisterReceiver(SonyUsbPtpController c) {
        c.unregisterReceiver();
    }

    public static void restartLiveView(SonyUsbPtpController c, CoroutineScope scope, Function1<String, kotlin.Unit> onLog) {
        c.restartLiveView(scope, onLog);
    }

    /** suspend disconnect(onLog) — clean JVM name, direct call with the continuation. */
    public static Object disconnect(SonyUsbPtpController c, Function1<String, kotlin.Unit> onLog, Continuation<?> cont) {
        return c.disconnect(onLog, cont);
    }

    // ── Kotlin-mangled suspend API — reflection by exact JVM name ───────────
    // These are still the SAME AlphaBooth methods — only their names contain
    // hyphens (Kotlin value-class mangling) which Java identifiers forbid.

    /** suspend openAndConnect-BWLJW6A(device, scope, onLog): Result<CameraExposureInfo>. */
    public static Object openAndConnect(
            SonyUsbPtpController c,
            UsbDevice device,
            CoroutineScope scope,
            Function1<String, kotlin.Unit> onLog,
            Continuation<?> cont) {
        return invokeMangled(c, "openAndConnect-BWLJW6A",
                new Class<?>[]{UsbDevice.class, CoroutineScope.class, Function1.class, Continuation.class},
                device, scope, onLog, cont);
    }

    /** suspend capturePhotoBytes-gIAlu-s(onLog): Result<ByteArray?>. */
    public static Object capturePhotoBytes(
            SonyUsbPtpController c,
            Function1<String, kotlin.Unit> onLog,
            Continuation<?> cont) {
        return invokeMangled(c, "capturePhotoBytes-gIAlu-s",
                new Class<?>[]{Function1.class, Continuation.class},
                onLog, cont);
    }

    /** suspend downloadPendingPhysicalPhoto-gIAlu-s(onLog): Result<ByteArray?>. */
    public static Object downloadPendingPhysicalPhoto(
            SonyUsbPtpController c,
            Function1<String, kotlin.Unit> onLog,
            Continuation<?> cont) {
        return invokeMangled(c, "downloadPendingPhysicalPhoto-gIAlu-s",
                new Class<?>[]{Function1.class, Continuation.class},
                onLog, cont);
    }

    private static Object invokeMangled(Object target, String name, Class<?>[] paramTypes, Object... args) {
        try {
            Method m = target.getClass().getMethod(name, paramTypes);
            return m.invoke(target, args);
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException("AlphaBooth engine method missing: " + name, e);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException("AlphaBooth engine method inaccessible: " + name, e);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException) throw (RuntimeException) cause;
            if (cause instanceof Error) throw (Error) cause;
            throw new IllegalStateException("AlphaBooth engine call failed: " + name, cause);
        }
    }
}
