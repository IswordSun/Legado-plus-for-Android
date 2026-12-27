package org.legado.companion;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.ImageFormat;
import android.graphics.Matrix;
import android.graphics.SurfaceTexture;
import android.graphics.Typeface;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Size;
import android.view.Gravity;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.google.zxing.BinaryBitmap;
import com.google.zxing.PlanarYUVLuminanceSource;
import com.google.zxing.ReaderException;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.qrcode.QRCodeReader;

import java.nio.ByteBuffer;
import java.util.Arrays;

/** Internal camera screen. Only the caller may interpret or accept a scanned address. */
public final class ScanActivity extends Activity implements TextureView.SurfaceTextureListener {
    private static final int GREEN = 0xff145640;
    private final HandlerThread decoder = new HandlerThread("pairing-qr");
    private Handler background;
    private TextureView preview;
    private TextView status;
    private boolean resumed;
    private CameraDevice.StateCallback opening;
    private CameraDevice camera;
    private Surface output;
    private ImageReader reader;

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private TextView label(LinearLayout parent, String text, int size, int color) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(size);
        view.setTextColor(color);
        view.setGravity(Gravity.CENTER);
        view.setPadding(0, dp(12), 0, dp(12));
        parent.addView(view, -1, -2);
        return view;
    }

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        decoder.start();
        background = new Handler(decoder.getLooper());
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(0xffffffff);
        scroll.setOnApplyWindowInsetsListener((v, insets) -> {
            v.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                    insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            return insets;
        });
        LinearLayout body = new LinearLayout(this);
        body.setPadding(dp(24), dp(18), dp(24), dp(18));
        body.setGravity(Gravity.CENTER_HORIZONTAL);
        body.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(body, -1, -2);
        label(body, "扫描 Kindle 配对码", 23, 0xff141c19).setTypeface(null, Typeface.BOLD);
        status = label(body, "正在打开相机…", 15, 0xff404d48);
        preview = new TextureView(this) {
            @Override protected void onMeasure(int widthSpec, int heightSpec) {
                int side = Math.min(MeasureSpec.getSize(widthSpec), dp(340));
                setMeasuredDimension(side, side);
            }
        };
        preview.setSurfaceTextureListener(this);
        body.addView(preview, -1, -2);
        TextView manual = label(body, "手动输入（仅辅助授权）", 17, GREEN);
        manual.setMinHeight(dp(56));
        manual.setOnClickListener(v -> {
            setResult(RESULT_FIRST_USER);
            finish();
        });
        setContentView(scroll);
        if (state == null && !hasPermission()) requestPermissions(new String[]{Manifest.permission.CAMERA}, 1);
    }

    private boolean hasPermission() {
        return checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
    }

    @Override public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (request == 1) start();
    }

    @Override protected void onResume() { super.onResume(); resumed = true; start(); }
    @Override protected void onPause() { resumed = false; stop(); super.onPause(); }
    @Override protected void onDestroy() { decoder.quitSafely(); super.onDestroy(); }
    @Override public void onSurfaceTextureAvailable(SurfaceTexture t, int w, int h) { start(); }
    @Override public void onSurfaceTextureSizeChanged(SurfaceTexture t, int w, int h) { stop(); start(); }
    @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture t) { stop(); return true; }
    @Override public void onSurfaceTextureUpdated(SurfaceTexture t) {}

    private void stop() {
        opening = null;
        if (camera != null) camera.close();
        if (output != null) output.release();
        // Close on the decode thread so a frame's buffer cannot disappear mid-read.
        if (reader != null) background.post(reader::close);
        camera = null;
        output = null;
        reader = null;
    }

    private void unavailable() {
        stop();
        preview.setVisibility(View.GONE);
        status.setText("相机暂时不可用，手机伴读需要扫码");
    }

    private void start() {
        if (!resumed || isFinishing() || opening != null) return;
        if (!hasPermission()) {
            preview.setVisibility(View.GONE);
            status.setText("手机伴读需要相机权限，请允许扫码");
            return;
        }
        preview.setVisibility(View.VISIBLE);
        if (!preview.isAvailable()) return;
        status.setText("正在打开相机…");
        CameraManager manager = getSystemService(CameraManager.class);
        try {
            for (String id : manager.getCameraIdList()) {
                CameraCharacteristics info = manager.getCameraCharacteristics(id);
                if (!Integer.valueOf(CameraCharacteristics.LENS_FACING_BACK)
                        .equals(info.get(CameraCharacteristics.LENS_FACING))) continue;
                StreamConfigurationMap map = info.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
                if (map == null) continue;
                Size size = null;
                Size[] supported = map.getOutputSizes(SurfaceTexture.class);
                for (Size candidate : map.getOutputSizes(ImageFormat.YUV_420_888)) {
                    if (!Arrays.asList(supported).contains(candidate)) continue;
                    if (Math.max(candidate.getWidth(), candidate.getHeight()) > 1280) continue;
                    if (size == null || candidate.getHeight() > size.getHeight()) size = candidate;
                }
                if (size == null) continue;
                prepare(info, size);
                opening = new CameraDevice.StateCallback() {
                    @Override public void onOpened(CameraDevice device) {
                        if (opening != this) { device.close(); return; }
                        camera = device;
                        configure(device, info);
                    }
                    @Override public void onDisconnected(CameraDevice device) {
                        device.close();
                        if (opening == this) unavailable();
                    }
                    @Override public void onError(CameraDevice device, int error) { onDisconnected(device); }
                };
                manager.openCamera(id, opening, null);
                return;
            }
        } catch (CameraAccessException | RuntimeException ignored) {
            // Includes a camera disabled by device policy or permission revoked mid-open.
        }
        unavailable();
    }

    private void prepare(CameraCharacteristics info, Size size) {
        int width = size.getWidth(), height = size.getHeight();
        SurfaceTexture texture = preview.getSurfaceTexture();
        texture.setDefaultBufferSize(width, height);
        output = new Surface(texture);
        float center = preview.getWidth() / 2f;
        boolean swap = info.get(CameraCharacteristics.SENSOR_ORIENTATION) % 180 != 0;
        float side = Math.min(width, height);
        Matrix matrix = new Matrix();
        matrix.setScale((swap ? height : width) / side, (swap ? width : height) / side, center, center);
        matrix.postRotate(-90 * preview.getDisplay().getRotation(), center, center);
        preview.setTransform(matrix);

        reader = ImageReader.newInstance(width, height, ImageFormat.YUV_420_888, 2);
        reader.setOnImageAvailableListener(new ImageReader.OnImageAvailableListener() {
            private final ScanDecoder qr = new ScanDecoder();
            private long next;
            @Override public void onImageAvailable(ImageReader source) {
                try (Image image = source.acquireLatestImage()) {
                    long now = SystemClock.elapsedRealtime();
                    if (image == null || now < next) return;
                    next = now + 160;
                    Image.Plane y = image.getPlanes()[0];
                    String raw = qr.read(y.getBuffer(), width, height, y.getRowStride());
                    if (raw == null) return;
                    runOnUiThread(() -> {
                        if (reader != source || !resumed || isFinishing()) return;
                        stop();
                        setResult(RESULT_OK, new Intent().putExtra("qr", raw));
                        finish();
                    });
                } catch (IllegalStateException ignored) {
                    // A frame notification may already be queued when the camera closes.
                }
            }
        }, background);
    }

    private void configure(CameraDevice device, CameraCharacteristics info) {
        try {
            Surface frame = reader.getSurface();
            CaptureRequest.Builder request = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            for (int mode : info.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)) {
                if (mode == CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                    request.set(CaptureRequest.CONTROL_AF_MODE, mode);
            }
            request.addTarget(output);
            request.addTarget(frame);
            device.createCaptureSession(Arrays.asList(output, frame), new CameraCaptureSession.StateCallback() {
                @Override public void onConfigured(CameraCaptureSession session) {
                    if (device != camera) return;
                    try {
                        session.setRepeatingRequest(request.build(), null, null);
                        status.setText("将 Kindle 上的配对二维码对准取景框");
                    } catch (CameraAccessException | RuntimeException e) { unavailable(); }
                }
                @Override public void onConfigureFailed(CameraCaptureSession session) {
                    if (device == camera) unavailable();
                }
            }, null);
        } catch (CameraAccessException | RuntimeException e) { unavailable(); }
    }
}

/** Decode only the centered square shown by the preview. YUV_420_888 luma has pixel stride 1. */
final class ScanDecoder {
    private final QRCodeReader qr = new QRCodeReader();
    private byte[] pixels = new byte[0];

    String read(ByteBuffer luma, int width, int height, int stride) {
        int side = Math.min(width, height);
        int offset = luma.position() + (height - side) / 2 * stride + (width - side) / 2;
        if (pixels.length != side * side) pixels = new byte[side * side];
        for (int row = 0; row < side; row++) {
            luma.position(offset + row * stride);
            luma.get(pixels, row * side, side);
        }
        PlanarYUVLuminanceSource source =
                new PlanarYUVLuminanceSource(pixels, side, side, 0, 0, side, side, false);
        try {
            return qr.decode(new BinaryBitmap(new HybridBinarizer(source))).getText();
        } catch (ReaderException notFound) {
            return null;
        }
    }
}
