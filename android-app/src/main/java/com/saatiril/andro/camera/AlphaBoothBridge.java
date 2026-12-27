package com.saatiril.andro.camera;

import android.content.Context;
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
 * WHY JAVA — HARD REQUIREMENT: the AlphaBooth classes were compiled with
 * Kotlin 2.4.0. This app compiles with Kotlin 1.9, which REFUSES to read
 * metadata newer than 2.0.0 — any Kotlin-side reference to
 * com.example.camera.* / com.example.data.model.* is a compile error.
 * Java sees plain JVM methods and never reads Kotlin metadata, so ALL
 * access to the engine goes through this class with the controller typed
 * as plain Object on the Kotlin-facing surface.
 *
 * The three Kotlin-mangled method names (openAndConnect-BWLJW6A,
 * capturePhotoBytes-gIAlu-s, downloadPendingPhysicalPhoto-gIAlu-s) contain
 * hyphens and cannot be Java identifiers — invoked via reflection by exact
 * name + parameter types. Everything else is a direct Java call.
 * No camera logic lives here whatsoever.
 */
public final class AlphaBoothBridge {

    private AlphaBoothBridge() {}

    /**
     * Interprets the RAW underlying value delivered by an AlphaBooth mangled
     * suspend method (Kotlin value-class suspend ABI) — mirrors exactly what
     * AlphaBooth's own compiler-generated caller does with
     * kotlin.Result.exceptionOrNull-impl(rawValue):
     *   - kotlin.Result.Failure wrapper (how Result.failure(e) is stored) → e
     *   - a raw Throwable (engine threw / delivered exception) → itself
     *   - anything else → null = success payload
     */
    public static Throwable extractFailure(Object rawValue) {
        if (rawValue == null) return null;
        if (rawValue instanceof kotlin.Result.Failure) {
            return ((kotlin.Result.Failure) rawValue).exception;
        }
        if (rawValue instanceof Throwable) {
            return (Throwable) rawValue;
        }
        return null;
    }

    private static SonyUsbPtpController engine(Object controller) {
        return (SonyUsbPtpController) controller;
    }

    // ── Construction ────────────────────────────────────────────────────────

    public static Object createController(Context context) {
        return new SonyUsbPtpController(context);
    }

    // ── Clean (non-mangled) API — direct Java calls ─────────────────────────

    public static StateFlow<android.graphics.Bitmap> getLiveFrame(Object controller) {
        return engine(controller).getLiveFrame();
    }

    /** Raw exposure flow — read the model name via [exposureModelName]. */
    public static StateFlow<?> getExposure(Object controller) {
        return engine(controller).getExposure();
    }

    public static String exposureModelName(Object exposureInfo) {
        if (exposureInfo == null) return null;
        return ((CameraExposureInfo) exposureInfo).getModelName();
    }

    public static StateFlow<Boolean> isStreaming(Object controller) {
        return engine(controller).isStreaming();
    }

    public static SharedFlow<?> getPhysicalShutterEvents(Object controller) {
        return engine(controller).getPhysicalShutterEvents();
    }

    public static UsbDevice findBestCameraDevice(Object controller, String preferredDeviceName) {
        return engine(controller).findBestCameraDevice(preferredDeviceName);
    }

    public static boolean hasPermission(Object controller, UsbDevice device) {
        return engine(controller).hasPermission(device);
    }

    public static void requestPermission(Object controller, UsbDevice device) {
        engine(controller).requestPermission(device);
    }

    public static List<?> scanDevices(Object controller) {
        return engine(controller).scanDevices();
    }

    public static void registerReceiver(
            Object controller,
            Function2<UsbDevice, Boolean, kotlin.Unit> onPermission,
            Function1<UsbDevice, kotlin.Unit> onDetached) {
        engine(controller).registerReceiver(onPermission, onDetached);
    }

    public static void unregisterReceiver(Object controller) {
        engine(controller).unregisterReceiver();
    }

    public static void restartLiveView(Object controller, CoroutineScope scope, Function1<String, kotlin.Unit> onLog) {
        engine(controller).restartLiveView(scope, onLog);
    }

    /** suspend disconnect(onLog) — clean JVM name, direct call with the continuation. */
    @SuppressWarnings("unchecked")
    public static Object disconnect(Object controller, Function1<String, kotlin.Unit> onLog, Continuation<? super kotlin.Unit> cont) {
        return engine(controller).disconnect(onLog, cont);
    }

    // ── Kotlin-mangled suspend API — reflection by exact JVM name ───────────
    // These are still the SAME AlphaBooth methods — only their names contain
    // hyphens (Kotlin value-class mangling) which Java identifiers forbid.

    /** suspend openAndConnect-BWLJW6A(device, scope, onLog): Result<CameraExposureInfo>. */
    public static Object openAndConnect(
            Object controller,
            UsbDevice device,
            CoroutineScope scope,
            Function1<String, kotlin.Unit> onLog,
            Continuation<?> cont) {
        return invokeMangled(engine(controller), "openAndConnect-BWLJW6A",
                new Class<?>[]{UsbDevice.class, CoroutineScope.class, Function1.class, Continuation.class},
                device, scope, onLog, cont);
    }

    /** suspend capturePhotoBytes-gIAlu-s(onLog): Result<ByteArray?>. */
    public static Object capturePhotoBytes(
            Object controller,
            Function1<String, kotlin.Unit> onLog,
            Continuation<?> cont) {
        return invokeMangled(engine(controller), "capturePhotoBytes-gIAlu-s",
                new Class<?>[]{Function1.class, Continuation.class},
                onLog, cont);
    }

    /** suspend downloadPendingPhysicalPhoto-gIAlu-s(onLog): Result<ByteArray?>. */
    public static Object downloadPendingPhysicalPhoto(
            Object controller,
            Function1<String, kotlin.Unit> onLog,
            Continuation<?> cont) {
        return invokeMangled(engine(controller), "downloadPendingPhysicalPhoto-gIAlu-s",
                new Class<?>[]{Function1.class, Continuation.class},
                onLog, cont);
    }

    /**
     * Resolve every engine method this driver calls (clean + mangled).
     * Called once at init so a linkage failure surfaces immediately in the
     * diagnostics log instead of a silent generic error later.
     */
    public static void selfCheck(Object controller) {
        try {
            Class<?> c = engine(controller).getClass();
            Class<?> usbd = UsbDevice.class;
            Class<?> scope = CoroutineScope.class;
            Class<?> fn1 = Function1.class;
            Class<?> fn2 = Function2.class;
            Class<?> cont = Continuation.class;
            c.getConstructor(Context.class);
            c.getMethod("openAndConnect-BWLJW6A", usbd, scope, fn1, cont);
            c.getMethod("capturePhotoBytes-gIAlu-s", fn1, cont);
            c.getMethod("downloadPendingPhysicalPhoto-gIAlu-s", fn1, cont);
            c.getMethod("findBestCameraDevice", String.class);
            c.getMethod("disconnect", fn1, cont);
            c.getMethod("restartLiveView", scope, fn1);
            c.getMethod("registerReceiver", fn2, fn1);
            c.getMethod("getLiveFrame");
            c.getMethod("getExposure");
            c.getMethod("isStreaming");
            c.getMethod("getPhysicalShutterEvents");
            c.getMethod("scanDevices");
            c.getMethod("hasPermission", usbd);
            c.getMethod("requestPermission", usbd);
            c.getMethod("unregisterReceiver");
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException("AlphaBooth engine linkage broken: " + e.getMessage(), e);
        }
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
