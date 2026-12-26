package org.clipshot;

import android.app.Activity;
import android.content.pm.ActivityInfo;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.SurfaceTexture;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.os.Build;
import android.os.Bundle;
import android.util.Log;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.GestureDetector;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.TextView;
import android.widget.Toast;
import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** Shows the laptop's screen. Pinch or double-tap to zoom, drag to move, double-tap again to see all of it. */
public final class WatchActivity extends Activity implements TextureView.SurfaceTextureListener {
    private TextureView picture;
    private TextView message;
    private volatile boolean running;
    private volatile Socket socket;
    private Thread thread;
    private int videoWidth = 16, videoHeight = 9;
    private float zoom = 1, moveX, moveY;
    private Surface surface;
    private boolean ended; // with a message; a tap starts again

    private final Runnable paused = () -> { if (new Store(this).paused()) finish(); };

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        if (CastActivity.refused(this)) {
            finish();
            return;
        }
        SyncService.watch(paused);
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN);
        picture = new TextureView(this);
        picture.setSurfaceTextureListener(this);
        message = new TextView(this);
        message.setTextColor(Color.WHITE);
        message.setTextSize(18);
        message.setGravity(Gravity.CENTER);
        int pad = Math.round(32 * getResources().getDisplayMetrics().density);
        message.setPadding(pad, pad, pad, pad);
        FrameLayout page = new FrameLayout(this);
        page.setBackgroundColor(Color.BLACK);
        page.addView(picture);
        page.addView(message, new FrameLayout.LayoutParams(-1, -1));
        setContentView(page);

        ScaleGestureDetector pinch = new ScaleGestureDetector(this, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override public boolean onScale(ScaleGestureDetector d) {
                zoom(zoom * d.getScaleFactor(), d.getFocusX(), d.getFocusY());
                return true;
            }
        });
        GestureDetector drag = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onDown(MotionEvent e) { return true; }
            @Override public boolean onScroll(MotionEvent a, MotionEvent b, float dx, float dy) {
                moveX -= dx;
                moveY -= dy;
                fit();
                return true;
            }
            @Override public boolean onSingleTapUp(MotionEvent e) {
                if (ended) begin();
                return true;
            }
            @Override public boolean onDoubleTap(MotionEvent e) {
                zoom(zoom > 1.05f ? 1 : 2.5f, e.getX(), e.getY());
                return true;
            }
        });
        page.setOnTouchListener((v, e) -> {
            pinch.onTouchEvent(e);
            if (!pinch.isInProgress()) drag.onTouchEvent(e);
            return true;
        });
    }

    /** Keeps what is at this point of the screen where it is. */
    private void zoom(float to, float x, float y) {
        float before = zoom;
        zoom = Math.max(1, Math.min(8, to));
        x -= picture.getWidth() / 2f;
        y -= picture.getHeight() / 2f;
        moveX = x - (x - moveX) * zoom / before;
        moveY = y - (y - moveY) * zoom / before;
        fit();
    }

    private void fit() {
        float w = picture.getWidth(), h = picture.getHeight();
        if (w == 0 || h == 0) return;
        float scale = Math.min(w / videoWidth, h / videoHeight) * zoom;
        float shownW = videoWidth * scale, shownH = videoHeight * scale;
        float roomX = Math.max(0, (shownW - w) / 2), roomY = Math.max(0, (shownH - h) / 2);
        moveX = Math.max(-roomX, Math.min(roomX, moveX));
        moveY = Math.max(-roomY, Math.min(roomY, moveY));
        Matrix m = new Matrix();
        m.setScale(shownW / w, shownH / h, w / 2, h / 2);
        m.postTranslate(moveX, moveY);
        picture.setTransform(m);
        picture.invalidate();
    }

    private void say(String text) {
        runOnUiThread(() -> {
            message.setText(text);
            message.setBackgroundColor(text.isEmpty() ? 0 : 0xcc000000); // readable over the last picture
        });
    }

    @Override public void onSurfaceTextureAvailable(SurfaceTexture t, int w, int h) {
        running = true;
        surface = new Surface(t);
        begin();
    }

    private void begin() {
        ended = worked = false;
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        id = Long.toHexString(new java.security.SecureRandom().nextLong());
        thread = new Thread(this::watch, "watch");
        thread.start();
    }

    @Override public void onSurfaceTextureSizeChanged(SurfaceTexture t, int w, int h) { fit(); }
    @Override public void onSurfaceTextureUpdated(SurfaceTexture t) { }

    @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture t) {
        running = false;
        Socket s = socket;
        Thread last = thread;
        Surface old = surface;
        new Thread(() -> {
            if (s != null) Tunnel.shut(s);
            try {
                if (last != null) last.join(3000); // it may still be drawing
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            old.release();
            t.release();
        }).start();
        return false; // released above
    }

    @Override protected void onDestroy() {
        SyncService.unwatch(paused);
        super.onDestroy();
    }

    @Override protected void onStop() {
        super.onStop();
        finish(); // the laptop must not go on sending its screen to a phone nobody looks at
    }

    /** It can't go on by itself. */
    private void end(String text) {
        say(text + "\n\nTap to try again.");
        runOnUiThread(() -> {
            ended = true;
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON); // for a message, it needn't stay on
        });
    }

    private void watch() {
        // A drop, for example when the phone changes networks, must not need any tapping.
        for (int left = 4; running && left > 0; ) {
            long began = System.nanoTime();
            if (!watchOnce()) return;
            if (System.nanoTime() - began > 30_000_000_000L) left = 4;
            if (--left == 0) {
                end("Connection lost");
            } else if (running) {
                say("Reconnecting…");
                android.os.SystemClock.sleep(700);
            }
        }
    }

    /** Decodes, and shows each picture as soon as it is ready instead of when the next one arrives. */
    private final class Player {
        private final MediaCodec decoder = spare != null ? MediaCodec.createByCodecName(spare)
                : MediaCodec.createDecoderByType("video/avc");
        private final Thread out = new Thread(this::show, "pictures");
        private volatile boolean open = true;
        private long time;

        Player(int width, int height, Surface surface) throws IOException {
            MediaFormat f = MediaFormat.createVideoFormat("video/avc", width, height);
            f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 4_000_000);
            f.setInteger(MediaFormat.KEY_PRIORITY, 0);
            if (Build.VERSION.SDK_INT >= 30) f.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
            try {
                decoder.configure(f, surface, null, 0);
                decoder.start();
            } catch (RuntimeException e) {
                decoder.release();
                throw e;
            }
            out.start();
        }

        void add(byte[] data, boolean complete) throws IOException {
            int slot = decoder.dequeueInputBuffer(1_000_000);
            if (slot < 0) throw new Stuck();
            decoder.getInputBuffer(slot).put(data);
            decoder.queueInputBuffer(slot, 0, data.length, time += 33_000, complete ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0);
        }

        private void show() {
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            try {
                while (open) {
                    int i = decoder.dequeueOutputBuffer(info, 100_000);
                    if (i < 0) continue;
                    decoder.releaseOutputBuffer(i, true);
                    if (!shown) say("");
                    shown = true;
                }
            } catch (IllegalStateException e) {
                Log.w("ClipShot", "decoder failed", e); // add() fails as well then, and watching starts again
            }
        }

        void close() {
            open = false;
            try {
                out.join(); // looks at "open" every 0.1 s
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            decoder.release();
        }
    }

    private static final class Stuck extends IOException {
        Stuck() { super("decoder stuck"); }
    }

    private static volatile String spare; // the decoder in software, once the phone's own one has failed

    /** Returns false if there is no other decoder left to try. */
    private static boolean useSpare() {
        if (spare != null) return false;
        for (MediaCodecInfo i : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
            if (i.isEncoder() || !Arrays.asList(i.getSupportedTypes()).contains("video/avc")) continue;
            if (Build.VERSION.SDK_INT >= 29 ? !i.isSoftwareOnly() : !i.getName().startsWith("OMX.google.")) continue;
            spare = i.getName();
            return true;
        }
        return false;
    }

    /** The longest side this phone can decode quickly. The laptop sends its screen at full size if that is enough. */
    private static int longest() {
        for (MediaCodecInfo i : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
            if (i.isEncoder() || !Arrays.asList(i.getSupportedTypes()).contains("video/avc")) continue;
            return i.getCapabilitiesForType("video/avc").getVideoCapabilities().areSizeAndRateSupported(2560, 1600, 30) ? 2560 : 1920;
        }
        return 1920;
    }

    private volatile boolean worked;
    private boolean explained;
    private volatile boolean shown; // since the last connection
    private volatile long heard; // when the laptop last sent anything; 0 before that
    private volatile String id; // tells the laptop which stream this replaces; a new one after it was stopped there

    /** The laptop sends something every second. Silence shows at once here, and the route is checked. */
    private void guard(Socket s) {
        Tunnel.thread(() -> {
            boolean told = false;
            while (running && socket == s && !s.isClosed()) {
                android.os.SystemClock.sleep(300);
                boolean quiet = heard != 0 && android.os.SystemClock.elapsedRealtime() - heard > 2500;
                if (quiet && !told) {
                    say("Reconnecting…");
                    Routes.get(this).doubt();
                } else if (told && !quiet) {
                    say("");
                }
                told = quiet;
            }
        });
    }

    /** Returns true when it is worth trying again. */
    private boolean watchOnce() {
        Player player = null;
        shown = false;
        try {
            say(worked ? "Reconnecting…" : "Connecting…\n\nIf the laptop asks, choose there what to share.");
            heard = 0;
            // Always the full size: over a slow connection there are fewer pictures, but small text can be read.
            String ask = "GET /screen?id=" + id + "&size=" + longest() + "&kbps=";
            Routes.Stream stream = Routes.get(this).stream(ask + 8000, ask + 1500, ask + 250);
            Socket s = socket = stream.socket;
            guard(s);
            DataInputStream in = new DataInputStream(new BufferedInputStream(new FilterInputStream(s.getInputStream()) {
                @Override public int read(byte[] b, int from, int most) throws IOException {
                    int n = super.read(b, from, most);
                    heard = android.os.SystemClock.elapsedRealtime();
                    return n;
                }
            }, 262_144));
            DataOutputStream answer = new DataOutputStream(socket.getOutputStream());
            while (running) {
                int kind = in.readUnsignedByte(), number = in.readInt(), size = in.readInt();
                if (size < 0 || size > 8_000_000) throw new IOException("bad frame");
                byte[] data = new byte[size];
                in.readFully(data);
                if (kind == 4) { // on purpose, so there is nothing to connect to again
                    running = false;
                    runOnUiThread(() -> {
                        Toast.makeText(getApplicationContext(), "The laptop stopped showing its screen", Toast.LENGTH_LONG).show();
                        finish();
                    });
                    return false;
                }
                if (kind == 3) {
                    // The size comes before the first frame, and again when a shared window changes its size.
                    String[] wh = new String(data, StandardCharsets.US_ASCII).split("x");
                    int w = Integer.parseInt(wh[0]), h = Integer.parseInt(wh[1]);
                    if (player != null) player.close();
                    player = null;
                    player = new Player(w, h, surface);
                    runOnUiThread(() -> {
                        videoWidth = w;
                        videoHeight = h;
                        // Held upright, a laptop's screen would be too small to read.
                        setRequestedOrientation(w > h ? ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                                : ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR);
                        fit();
                    });
                } else if (player != null && (kind == 1 || kind == 2)) {
                    player.add(data, kind == 2);
                    answer.write(new byte[] {1, (byte) (number >> 24), (byte) (number >> 16), (byte) (number >> 8), (byte) number});
                    if (!explained && stream.route.kind == Link.Route.BLUETOOTH) {
                        explained = true;
                        runOnUiThread(() -> Toast.makeText(this,
                                "Over Bluetooth the picture follows a few seconds behind. Wi-Fi is much faster.", Toast.LENGTH_LONG).show());
                    }
                }
            }
            return false;
        } catch (Link.Refused e) {
            end(e.getMessage());
            return false;
        } catch (IOException | RuntimeException e) {
            Log.w("ClipShot", "watching ended", e);
            worked |= shown;
            if (!running) return false;
            boolean decoding = e instanceof Stuck || e instanceof RuntimeException;
            if (decoding && !shown && useSpare()) return true;
            if (!worked) {
                end(e instanceof Link.Unreachable ? e.getMessage() : decoding ? "This phone can't play the picture" : "Connection lost");
            }
            return worked;
        } finally {
            if (player != null) player.close();
            if (socket != null) Tunnel.shut(socket);
        }
    }
}
