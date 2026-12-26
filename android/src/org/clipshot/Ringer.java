package org.clipshot;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.util.Log;
import java.io.IOException;

/** Makes this phone heard and felt: the alarm sound at full volume, which Android also plays when the phone is silent. */
final class Ringer {
    private static final long LONGEST_MS = 120_000;

    private final Context context;
    private final Store store;
    private final Runnable changed;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable enough = this::stop;
    private MediaPlayer player;
    private volatile boolean on;

    Ringer(Context context, Store store, Runnable changed) {
        this.context = context;
        this.store = store;
        this.changed = changed;
        restoreVolume(); // the phone may have been switched off while it rang
    }

    boolean on() { return on; }

    /** Returns false when it can neither be heard nor felt. */
    synchronized boolean start() {
        main.removeCallbacks(enough);
        main.postDelayed(enough, LONGEST_MS);
        if (on) return true;
        AudioAttributes alarm = new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build();
        AudioManager audio = context.getSystemService(AudioManager.class);
        try {
            if (store.alarmVolume() < 0) store.alarmVolume(audio.getStreamVolume(AudioManager.STREAM_ALARM));
            audio.setStreamVolume(AudioManager.STREAM_ALARM, audio.getStreamMaxVolume(AudioManager.STREAM_ALARM), 0);
        } catch (RuntimeException e) {
            Log.w("ClipShot", "volume stays as it is", e);
        }
        // The chosen alarm sound may be a file this app isn't allowed to read.
        for (int type : new int[] {RingtoneManager.TYPE_ALARM, RingtoneManager.TYPE_RINGTONE, RingtoneManager.TYPE_NOTIFICATION}) {
            Uri sound = RingtoneManager.getDefaultUri(type);
            MediaPlayer p = new MediaPlayer();
            try {
                p.setAudioAttributes(alarm);
                p.setWakeMode(context, PowerManager.PARTIAL_WAKE_LOCK);
                p.setDataSource(context, sound);
                p.setLooping(true);
                p.prepare();
                p.start();
                player = p;
                break;
            } catch (IOException | RuntimeException e) {
                Log.w("ClipShot", "can't play " + sound, e);
                p.release();
            }
        }
        Vibrator vibrator = context.getSystemService(Vibrator.class);
        boolean felt = vibrator != null && vibrator.hasVibrator();
        if (felt) vibrator.vibrate(VibrationEffect.createWaveform(new long[] {0, 700, 500}, 0), alarm);
        on = player != null || felt;
        if (on) changed.run();
        else stop();
        return on;
    }

    synchronized void stop() {
        main.removeCallbacks(enough);
        if (player != null) player.release();
        player = null;
        Vibrator vibrator = context.getSystemService(Vibrator.class);
        if (vibrator != null) vibrator.cancel();
        restoreVolume();
        if (!on) return;
        on = false;
        changed.run();
    }

    private void restoreVolume() {
        int before = store.alarmVolume();
        if (before < 0) return;
        try {
            context.getSystemService(AudioManager.class).setStreamVolume(AudioManager.STREAM_ALARM, before, 0);
        } catch (RuntimeException e) {
            Log.w("ClipShot", "volume stays as it is", e);
        }
        store.alarmVolume(-1);
    }
}
