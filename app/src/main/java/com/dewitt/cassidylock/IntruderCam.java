package com.dewitt.cassidylock;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.ImageFormat;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.view.Surface;

import androidx.core.content.ContextCompat;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.util.Arrays;

/**
 * Intruder selfie capture (v1.3.0): after a failed unlock attempt on
 * the lock screen (or the settings gate), quietly take one photo with
 * the FRONT camera and keep it in the app's private selfie store.
 *
 * Implementation notes:
 *  - Runs entirely on its own HandlerThread with the application
 *    context; every step is wrapped so a camera failure can NEVER
 *    disturb the authentication flow that triggered it.
 *  - No preview is shown anywhere: the capture session targets an
 *    ImageReader plus a tiny dummy SurfaceTexture (several camera HALs
 *    won't converge auto-exposure without a preview-class target).
 *    The lock screen itself is FLAG_SECURE and unchanged.
 *  - Requires the Camera runtime permission; without it (or with the
 *    feature toggled off) capture() is a silent no-op — the Settings
 *    screen says plainly that the permission is needed.
 *  - A hard timeout closes the camera after ~4 s whatever happens.
 */
public final class IntruderCam {

    private static final int WIDTH = 640;
    private static final int HEIGHT = 480;
    private static final long TIMEOUT_MS = 4_000;
    private static final long SETTLE_MS = 700;

    private IntruderCam() {}

    /** Fire-and-forget: attempt one front-camera capture. */
    public static void capture(Context ctx, String forPackage) {
        final Context app = ctx.getApplicationContext();
        try {
            if (!Prefs.selfieEnabled(app)) return;
            if (ContextCompat.checkSelfPermission(app, Manifest.permission.CAMERA)
                    != PackageManager.PERMISSION_GRANTED) return;
        } catch (Exception e) {
            return;
        }
        HandlerThread thread = new HandlerThread("intruder-cam");
        thread.start();
        Handler handler = new Handler(thread.getLooper());
        handler.post(() -> runCapture(app, thread, forPackage));
    }

    private static void runCapture(final Context app, final HandlerThread thread, String forPackage) {
        CameraDevice[] device = new CameraDevice[1];
        CameraCaptureSession[] session = new CameraCaptureSession[1];
        ImageReader[] reader = new ImageReader[1];
        SurfaceTexture[] dummy = new SurfaceTexture[1];
        Handler handler = new Handler(thread.getLooper());
        Runnable cleanup = () -> {
            try { if (session[0] != null) session[0].close(); } catch (Exception ignored) {}
            try { if (device[0] != null) device[0].close(); } catch (Exception ignored) {}
            try { if (reader[0] != null) reader[0].close(); } catch (Exception ignored) {}
            try { if (dummy[0] != null) dummy[0].release(); } catch (Exception ignored) {}
            thread.quitSafely();
        };
        handler.postDelayed(cleanup, TIMEOUT_MS);
        try {
            CameraManager manager = (CameraManager) app.getSystemService(Context.CAMERA_SERVICE);
            if (manager == null) { cleanup.run(); return; }
            String frontId = null;
            for (String id : manager.getCameraIdList()) {
                CameraCharacteristics chars = manager.getCameraCharacteristics(id);
                Integer facing = chars.get(CameraCharacteristics.LENS_FACING);
                if (facing != null && facing == CameraCharacteristics.LENS_FACING_FRONT) {
                    frontId = id;
                    break;
                }
            }
            if (frontId == null) { cleanup.run(); return; }

            reader[0] = ImageReader.newInstance(WIDTH, HEIGHT, ImageFormat.JPEG, 2);
            reader[0].setOnImageAvailableListener(r -> {
                try {
                    Image image = r.acquireLatestImage();
                    if (image != null) {
                        ByteBuffer buffer = image.getPlanes()[0].getBuffer();
                        byte[] bytes = new byte[buffer.remaining()];
                        buffer.get(bytes);
                        image.close();
                        File out = SelfieStore.newFile(app);
                        try (FileOutputStream fos = new FileOutputStream(out)) {
                            fos.write(bytes);
                        }
                        SelfieStore.prune(app);
                        HistoryLog.record(app, HistoryLog.SELFIE, forPackage, "front camera");
                    }
                } catch (Exception ignored) {
                } finally {
                    cleanup.run();
                }
            }, handler);

            dummy[0] = new SurfaceTexture(0);
            dummy[0].setDefaultBufferSize(WIDTH, HEIGHT);
            Surface dummySurface = new Surface(dummy[0]);

            manager.openCamera(frontId, new CameraDevice.StateCallback() {
                @Override
                public void onOpened(CameraDevice camera) {
                    device[0] = camera;
                    try {
                        camera.createCaptureSession(
                                Arrays.asList(reader[0].getSurface(), dummySurface),
                                new CameraCaptureSession.StateCallback() {
                                    @Override
                                    public void onConfigured(CameraCaptureSession s) {
                                        session[0] = s;
                                        handler.postDelayed(() -> {
                                            try {
                                                CaptureRequest.Builder b = camera.createCaptureRequest(
                                                        CameraDevice.TEMPLATE_STILL_CAPTURE);
                                                b.addTarget(reader[0].getSurface());
                                                b.set(CaptureRequest.CONTROL_AF_MODE,
                                                        CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
                                                b.set(CaptureRequest.CONTROL_AE_MODE,
                                                        CaptureRequest.CONTROL_AE_MODE_ON);
                                                s.capture(b.build(), null, handler);
                                            } catch (Exception e) {
                                                cleanup.run();
                                            }
                                        }, SETTLE_MS);
                                    }

                                    @Override
                                    public void onConfigureFailed(CameraCaptureSession s) {
                                        cleanup.run();
                                    }
                                }, handler);
                    } catch (Exception e) {
                        cleanup.run();
                    }
                }

                @Override
                public void onDisconnected(CameraDevice camera) {
                    cleanup.run();
                }

                @Override
                public void onError(CameraDevice camera, int error) {
                    cleanup.run();
                }
            }, handler);
        } catch (Exception e) {
            cleanup.run();
        }
    }
}
