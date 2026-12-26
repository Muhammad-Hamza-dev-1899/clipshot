package org.clipshot;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Display;
import android.view.Surface;
import android.widget.Toast;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.Socket;
import java.nio.ByteBuffer;

/** Sends this phone's screen to the laptop as H.264 video. The format is described in the laptop's screen.py. */
public final class CastService extends Service {
    static volatile boolean active;
    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile boolean running;
    private volatile Socket socket;
    private MediaProjection projection;
    private PowerManager.WakeLock awake;

    /** Stops showing this phone, if it is being shown. */
    static void end(Context c) {
        if (active) c.startService(new Intent(c, CastService.class).setAction("stop"));
    }

    @Override public int onStartCommand(Intent intent, int flags, int id) {
        if (intent == null || "stop".equals(intent.getAction())) {
            stop();
            return START_NOT_STICKY;
        }
        NotificationManager manager = getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel("cast", "Screen sharing", NotificationManager.IMPORTANCE_LOW));
        PendingIntent stop = PendingIntent.getService(this, 30, new Intent(this, CastService.class).setAction("stop"),
                PendingIntent.FLAG_IMMUTABLE);
        Notification n = new Notification.Builder(this, "cast").setSmallIcon(R.drawable.status).setColor(getColor(R.color.primary))
                .setContentTitle("Your screen is shown on the laptop").setOngoing(true)
                .addAction(new Notification.Action.Builder(null, "Stop", stop).build()).build();
        if (Build.VERSION.SDK_INT >= 29) startForeground(30, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        else startForeground(30, n);
        if (running) return START_NOT_STICKY;
        Intent consent = intent.getParcelableExtra("consent");
        projection = getSystemService(MediaProjectionManager.class).getMediaProjection(Activity.RESULT_OK, consent);
        projection.registerCallback(new MediaProjection.Callback() {
            @Override public void onStop() { stop(); }
        }, main);
        running = active = true;
        SyncService.changed();
        awake = getSystemService(PowerManager.class).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "clipshot:cast");
        awake.acquire(6 * 3_600_000L);
        new Thread(this::share, "cast").start();
        return START_NOT_STICKY;
    }

    private void stop() {
        SyncService.changed();
        running = active = false; // the sending thread says goodbye to the laptop and closes the connection
        Socket s = socket;
        if (s != null) main.postDelayed(() -> new Thread(() -> Tunnel.shut(s)).start(), 1500); // in case it is stuck
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    @Override public void onDestroy() {
        running = active = false;
        SyncService.changed();
        if (projection != null) projection.stop();
        if (awake != null) awake.release();
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    private void share() {
        String problem = null;
        Screen screen = new Screen();
        boolean worked = false;
        // Tries again after a drop, for example when the phone changes networks. Android would otherwise ask anew.
        for (int left = 4; running && left > 0; left--) {
            long began = System.nanoTime();
            try {
                connect(screen);
                worked = true;
                screen.run(new DataOutputStream(new BufferedOutputStream(socket.getOutputStream(), 65536)));
            } catch (Link.Refused e) {
                problem = e.getMessage();
                break;
            } catch (IOException | RuntimeException e) {
                if (!running) break;
                Log.w("ClipShot", "screen sharing interrupted", e);
                if (e instanceof MediaCodec.CodecException) screen.plain = true;
                if (System.nanoTime() - began > 30_000_000_000L) left = 5;
                if (!worked && e instanceof Link.Unreachable) {
                    problem = e.getMessage();
                    break;
                }
                if (left == 1) problem = "Screen sharing stopped: connection lost";
                else android.os.SystemClock.sleep(700);
            } finally {
                Socket s = socket;
                if (s != null) Tunnel.shut(s);
            }
        }
        screen.close();
        String shown = problem;
        main.post(() -> {
            if (shown != null) Toast.makeText(this, shown, Toast.LENGTH_LONG).show();
            stop();
        });
    }

    private void connect(Screen screen) throws IOException {
        Routes.Stream stream = Routes.get(this).stream("POST /screen", "POST /screen", "POST /screen");
        Socket s = socket = stream.socket;
        boolean blue = stream.route.kind == Link.Route.BLUETOOTH, far = stream.route.kind == Link.Route.FAR;
        Pace pace = blue ? new Pace(250, 60, 1500, 1, 0.3) : new Pace(far ? 1500 : 6000, 300, 12000, 0.3, 0.25);
        screen.use(pace, blue);
        DataInputStream answers = new DataInputStream(s.getInputStream());
        s.setSoTimeout(0); // nothing comes back while the picture stands still
        new Thread(() -> {
            try {
                while (true) {
                    int kind = answers.readUnsignedByte(), number = answers.readInt();
                    if (kind == 1) pace.confirmed(number, System.nanoTime() / 1e9);
                    else if (kind == 2) screen.wantKey = true;
                    else if (kind == 3) break;
                }
                main.post(this::stop); // the window on the laptop was closed
            } catch (IOException e) {
                // the sending side notices as well and tries again
            }
        }, "cast answers").start();
    }

    /**
     * Captures and encodes, one picture at a time, whenever there is room for it on the connection. Pictures are left out
     * before they are encoded, so each one builds on what the laptop already has.
     */
    private final class Screen {
        private static final int LONGEST = 1920;
        private static final long SECOND = 1_000_000_000L;
        private Pace pace;
        private Pace.Still still;
        private boolean slow;
        volatile boolean wantKey;
        private final Display display = getSystemService(DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY);
        private Painter painter;
        private VirtualDisplay mirror;
        private MediaCodec encoder;
        private Surface surface;
        private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        private boolean plain; // this phone's encoder doesn't work with the finer settings
        private int width, height, number;
        private double aim;
        private long time, spoke, waiting; // waiting: since when the encoder owes a picture, 0 if it doesn't
        private byte[] header = new byte[0];

        /** For a new connection. It starts with a complete picture. */
        void use(Pace pace, boolean slow) {
            this.pace = pace;
            this.slow = slow;
            still = new Pace.Still();
            wantKey = false;
            end();
        }

        /** Returns true when the size differs from the one in use. */
        private boolean measure() {
            DisplayMetrics m = new DisplayMetrics();
            display.getRealMetrics(m);
            double scale = Math.min(1, LONGEST / (double) Math.max(m.widthPixels, m.heightPixels));
            int w = Math.max(16, (int) (m.widthPixels * scale) / 16 * 16), h = Math.max(16, (int) (m.heightPixels * scale) / 16 * 16);
            if (w == width && h == height) return false;
            width = w;
            height = h;
            return true;
        }

        private void start() throws IOException {
            try {
                open();
            } catch (IllegalArgumentException | IllegalStateException e) { // every maker has an encoder of its own
                if (plain) throw e;
                Log.w("ClipShot", "the encoder refuses the settings, trying plain ones", e);
                plain = true;
                end();
                open();
            }
            if (painter == null) painter = new Painter(main);
            painter.to(surface, width, height);
            int dpi = getResources().getDisplayMetrics().densityDpi;
            if (mirror == null) {
                mirror = projection.createVirtualDisplay("ClipShot", width, height, dpi,
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, painter.input, null, main);
            } else {
                mirror.resize(width, height, dpi);
                mirror.setSurface(painter.input);
            }
            waiting = 0;
            still.changed();
        }

        private void open() throws IOException {
            MediaFormat f = MediaFormat.createVideoFormat("video/avc", width, height);
            f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            f.setInteger(MediaFormat.KEY_BIT_RATE, (int) ((aim = pace.kbps()) * 1000));
            // Over Bluetooth a picture goes out when there is room for one, so each may be as big as a second of data.
            // For the encoder that means: as if there was a second between them. See also draw().
            encoder = MediaCodec.createEncoderByType("video/avc");
            MediaCodecInfo.CodecCapabilities can = encoder.getCodecInfo().getCapabilitiesForType("video/avc");
            int rate = slow && !plain ? 1 : 30;
            f.setInteger(MediaFormat.KEY_FRAME_RATE, can.getVideoCapabilities().getSupportedFrameRates().clamp(rate));
            f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 3600); // none gets lost, so one complete picture is enough
            f.setInteger(MediaFormat.KEY_PRIORITY, 0);
            if (!plain && Build.VERSION.SDK_INT >= 31
                    && can.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_QpBounds)) {
                f.setInteger(MediaFormat.KEY_VIDEO_QP_MAX, slow ? 45 : 38); // how much detail a picture may lose at most
                // And at least: some encoders don't keep to the amount of data, and make every picture of a new screen finer
                // than anyone can see. Over Bluetooth it would be under way for almost three seconds.
                f.setInteger(MediaFormat.KEY_VIDEO_QP_MIN, slow ? 32 : 28);
            }
            encoder.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            surface = encoder.createInputSurface();
            encoder.start();
        }

        private void end() {
            if (encoder == null) return;
            try {
                if (painter != null) painter.to(null, 0, 0);
            } catch (IOException | RuntimeException e) {
                painter.close(); // the next start gets a new one
                painter = null;
            }
            try {
                encoder.stop();
            } catch (RuntimeException e) {
                // it had failed already
            }
            encoder.release();
            encoder = null;
            if (surface != null) surface.release();
            surface = null;
        }

        void run(DataOutputStream out) throws IOException {
            long drawn = 0, moved = 0, pause = SECOND / (slow ? 10 : 30);
            boolean doubted = false;
            spoke = System.nanoTime();
            while (running) {
                if (measure() || encoder == null) {
                    end();
                    start();
                }
                long now = System.nanoTime();
                boolean quiet = pace.overdue(now / 1e9) > 2.5;
                if (quiet && !doubted) Routes.get(CastService.this).doubt();
                doubted = quiet;
                if (now - spoke > 3 * SECOND) frame(out, 0, 0, new byte[0], 0);
                pass(out, 0); // one that took the encoder longer
                if (!pace.room(100)) continue;
                long early = (pause - (System.nanoTime() - drawn)) / 1_000_000;
                if (early > 0) android.os.SystemClock.sleep(early);
                boolean calm = System.nanoTime() - moved > SECOND / 2;
                if (painter.take(still.more() ? 0 : 100)) {
                    // Over Bluetooth a half-scrolled screen would only keep the finished one waiting.
                    long end = System.nanoTime() + SECOND * 7 / 10;
                    while (slow && calm && System.nanoTime() < end && painter.take(100)) continue;
                    still.changed();
                    moved = System.nanoTime();
                }
                if (wantKey) {
                    wantKey = false;
                    set(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
                    still.changed();
                }
                if (!still.more() || !painter.any()) {
                    if (!painter.any()) painter.take(100);
                    continue;
                }
                double kbps = pace.kbps();
                if (kbps != aim) set(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, (int) ((aim = kbps) * 1000));
                drawn = System.nanoTime();
                time = slow && !plain ? time + SECOND : Math.max(time + 1_000_000, drawn);
                if (waiting == 0) waiting = drawn;
                if (drawn - waiting > 3 * SECOND) {
                    plain = true;
                    throw new IOException("the encoder doesn't answer");
                }
                painter.draw(time);
                pass(out, slow ? 300 : 30);
            }
            frame(out, 4, 0, new byte[0], 0); // stopped on purpose, so the laptop closes the window at once
        }

        /** Sends what the encoder has finished. Waits this long for the first. */
        private void pass(DataOutputStream out, long ms) throws IOException {
            for (int i; (i = encoder.dequeueOutputBuffer(info, ms * 1000)) != MediaCodec.INFO_TRY_AGAIN_LATER; ) {
                if (i < 0) continue;
                ByteBuffer data = encoder.getOutputBuffer(i);
                byte[] bytes = new byte[info.size];
                data.position(info.offset);
                data.get(bytes);
                boolean key = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
                encoder.releaseOutputBuffer(i, false);
                if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                    header = bytes; // goes in front of every complete picture
                    continue;
                }
                waiting = 0;
                ms = 0;
                still.sent(bytes.length);
                pace.sent(++number, bytes.length, System.nanoTime() / 1e9);
                frame(out, key ? 2 : 1, number, bytes, key ? header.length : 0);
            }
        }

        private void frame(DataOutputStream out, int kind, int number, byte[] data, int before) throws IOException {
            out.writeByte(kind);
            out.writeInt(number);
            out.writeInt(before + data.length);
            out.write(header, 0, before);
            out.write(data);
            out.flush();
            spoke = System.nanoTime();
        }

        private void set(String what, int value) {
            Bundle b = new Bundle();
            b.putInt(what, value);
            encoder.setParameters(b);
        }

        void close() {
            if (mirror != null) mirror.release();
            end();
            if (painter != null) painter.close();
        }
    }
}
