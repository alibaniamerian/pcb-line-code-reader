package com.ozak.lasercam;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.ImageFormat;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.*;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Main back camera (physical id "0") only: no logical multi-camera, so no automatic lens switch.
 * Stills are full sensor resolution, raw sensor orientation (JPEG_ORIENTATION 0), OIS off, no zoom crop,
 * scene mode off, focus fixed (AF off + LENS_FOCUS_DISTANCE). Each photo is a new capture made after the request.
 */
final class CameraController {
    static final String CAMERA_ID = "0";
    static final int WIDTH = 4000, HEIGHT = 3000, PREVIEW_W = 1440, PREVIEW_H = 1080;

    interface Listener { void onState(String text); }

    static final class Photo {
        final byte[] jpeg; final long capturedMillis; final Float focusDiopters;
        Photo(byte[] jpeg, long capturedMillis, Float focusDiopters) { this.jpeg = jpeg; this.capturedMillis = capturedMillis; this.focusDiopters = focusDiopters; }
    }

    private final Context context; private final Listener listener;
    private HandlerThread thread; private Handler handler;
    private CameraDevice device; private CameraCaptureSession session; private ImageReader reader;
    private Surface previewSurface; private SurfaceTexture texture;
    private volatile Float lockedDiopters; private volatile Float lastResultDiopters;
    private volatile boolean ready; private volatile String hardwareLevel = "?"; private volatile int sensorOrientation = -1;

    CameraController(Context context, Listener listener) { this.context = context.getApplicationContext(); this.listener = listener; }

    boolean ready() { return ready; }
    Float lockedDiopters() { return lockedDiopters; }
    Float lastResultDiopters() { return lastResultDiopters; }
    String hardwareLevel() { return hardwareLevel; }
    int sensorOrientation() { return sensorOrientation; }

    void setLockedDiopters(Float d) { lockedDiopters = d; if (handler != null) handler.post(this::startPreview); }

    @SuppressLint("MissingPermission")
    void open(SurfaceTexture previewTexture) {
        texture = previewTexture;
        thread = new HandlerThread("camera"); thread.start(); handler = new Handler(thread.getLooper());
        try {
            CameraManager manager = (CameraManager) context.getSystemService(Context.CAMERA_SERVICE);
            CameraCharacteristics c = manager.getCameraCharacteristics(CAMERA_ID);
            Integer level = c.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL);
            hardwareLevel = level == null ? "?" : level == CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED ? "LIMITED" : level == CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL ? "FULL" : level == CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3 ? "LEVEL_3" : level == CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY ? "LEGACY" : String.valueOf(level);
            Integer so = c.get(CameraCharacteristics.SENSOR_ORIENTATION); sensorOrientation = so == null ? -1 : so;
            reader = ImageReader.newInstance(WIDTH, HEIGHT, ImageFormat.JPEG, 2);
            manager.openCamera(CAMERA_ID, new CameraDevice.StateCallback() {
                @Override public void onOpened(CameraDevice d) { device = d; createSession(); }
                @Override public void onDisconnected(CameraDevice d) { ready = false; d.close(); device = null; listener.onState("Camera disconnected (another app may be using it)."); }
                @Override public void onError(CameraDevice d, int error) { ready = false; d.close(); device = null; listener.onState("Camera error " + error + "."); }
            }, handler);
        } catch (Exception e) { listener.onState("Camera open failed: " + e.getClass().getSimpleName()); }
    }

    private void createSession() {
        try {
            texture.setDefaultBufferSize(PREVIEW_W, PREVIEW_H); previewSurface = new Surface(texture);
            device.createCaptureSession(Arrays.asList(previewSurface, reader.getSurface()), new CameraCaptureSession.StateCallback() {
                @Override public void onConfigured(CameraCaptureSession s) { session = s; ready = true; startPreview(); }
                @Override public void onConfigureFailed(CameraCaptureSession s) { listener.onState("Camera session failed."); }
            }, handler);
        } catch (Exception e) { listener.onState("Camera session failed: " + e.getClass().getSimpleName()); }
    }

    /** Fixed settings shared by preview and stills. */
    private void fixed(CaptureRequest.Builder b, Float diopters) {
        b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
        b.set(CaptureRequest.CONTROL_SCENE_MODE, CaptureRequest.CONTROL_SCENE_MODE_DISABLED);
        b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF);
        b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF);
        if (diopters != null) { b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF); b.set(CaptureRequest.LENS_FOCUS_DISTANCE, diopters); }
        else b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
    }

    private final CameraCaptureSession.CaptureCallback previewCallback = new CameraCaptureSession.CaptureCallback() {
        @Override public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest r, TotalCaptureResult result) { Float f = result.get(CaptureResult.LENS_FOCUS_DISTANCE); if (f != null) lastResultDiopters = f; }
    };

    private void startPreview() {
        if (session == null || device == null) return;
        try {
            CaptureRequest.Builder b = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            b.addTarget(previewSurface); fixed(b, lockedDiopters);
            session.setRepeatingRequest(b.build(), previewCallback, handler);
        } catch (Exception e) { listener.onState("Preview failed: " + e.getClass().getSimpleName()); }
    }

    /** One autofocus run on what the camera sees now (the table), then lock: callback gets the focused distance in diopters, or null. */
    void focusOnceAndLock(java.util.function.Consumer<Float> done) {
        handler.post(() -> {
            if (session == null || device == null) { done.accept(null); return; }
            try {
                session.stopRepeating();
                CaptureRequest.Builder b = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                b.addTarget(previewSurface); fixed(b, null);
                b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO);
                session.setRepeatingRequest(b.build(), null, handler);
                b.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START);
                final long deadline = System.currentTimeMillis() + 6000;
                session.capture(b.build(), new CameraCaptureSession.CaptureCallback() {
                    boolean finished;
                    @Override public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest r, TotalCaptureResult result) { watch(s, result); }
                    void watch(CameraCaptureSession s, TotalCaptureResult result) {
                        if (finished) return;
                        Integer st = result.get(CaptureResult.CONTROL_AF_STATE); Float f = result.get(CaptureResult.LENS_FOCUS_DISTANCE);
                        boolean locked = st != null && (st == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED || st == CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED);
                        if (locked || System.currentTimeMillis() > deadline) {
                            finished = true;
                            Float value = locked && st == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED ? f : null;
                            if (value != null) lockedDiopters = value;
                            startPreview(); done.accept(value); return;
                        }
                        try { // keep polling AF state with plain preview frames
                            CaptureRequest.Builder p = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                            p.addTarget(previewSurface); fixed(p, null); p.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO);
                            s.capture(p.build(), this, handler);
                        } catch (Exception e) { finished = true; startPreview(); done.accept(null); }
                    }
                }, handler);
            } catch (Exception e) { startPreview(); done.accept(null); }
        });
    }

    /** Takes a new full-resolution still now. Throws IllegalStateException with a short reason when not possible. */
    Photo takePhoto() throws Exception {
        if (!ready || session == null || device == null) throw new IllegalStateException("camera not ready");
        final Float d = lockedDiopters; if (d == null) throw new IllegalStateException("focus not locked");
        final byte[][] jpeg = new byte[1][]; final TotalCaptureResult[] res = new TotalCaptureResult[1]; final String[] err = new String[1];
        final CountDownLatch latch = new CountDownLatch(2);
        handler.post(() -> {
            try {
                Image stale; while ((stale = reader.acquireLatestImage()) != null) stale.close();
                reader.setOnImageAvailableListener(r -> {
                    Image img = r.acquireNextImage(); if (img == null) return;
                    try { ByteBuffer buf = img.getPlanes()[0].getBuffer(); byte[] out = new byte[buf.remaining()]; buf.get(out); if (jpeg[0] == null) { jpeg[0] = out; latch.countDown(); } }
                    finally { img.close(); }
                }, handler);
                CaptureRequest.Builder b = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);
                b.addTarget(reader.getSurface()); fixed(b, d);
                b.set(CaptureRequest.JPEG_ORIENTATION, 0);
                b.set(CaptureRequest.JPEG_QUALITY, (byte) 95);
                session.capture(b.build(), new CameraCaptureSession.CaptureCallback() {
                    @Override public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest r, TotalCaptureResult result) { res[0] = result; latch.countDown(); }
                    @Override public void onCaptureFailed(CameraCaptureSession s, CaptureRequest r, CaptureFailure f) { err[0] = "capture failed (" + f.getReason() + ")"; latch.countDown(); latch.countDown(); }
                }, handler);
            } catch (Exception e) { err[0] = "capture error: " + e.getClass().getSimpleName(); latch.countDown(); latch.countDown(); }
        });
        if (!latch.await(15, TimeUnit.SECONDS)) throw new IllegalStateException("capture timeout");
        if (err[0] != null) throw new IllegalStateException(err[0]);
        Float f = res[0] == null ? null : res[0].get(CaptureResult.LENS_FOCUS_DISTANCE);
        if (f != null) lastResultDiopters = f;
        return new Photo(jpeg[0], System.currentTimeMillis(), f);
    }

    void close() {
        ready = false;
        try { if (session != null) session.close(); } catch (Exception ignored) {}
        try { if (device != null) device.close(); } catch (Exception ignored) {}
        try { if (reader != null) reader.close(); } catch (Exception ignored) {}
        session = null; device = null; reader = null;
        if (thread != null) { thread.quitSafely(); thread = null; handler = null; }
    }
}
