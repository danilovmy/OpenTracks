package de.dennisguse.opentracks.otrava;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.preference.PreferenceManager;

import de.dennisguse.opentracks.R;

/**
 * Otrava: "pip – pip – piip" in the headphones every X km (Settings > Recording). All three beeps are the same soft
 * tone; the third one is a bit longer and a bit louder and marks the new kilometre. Plays as media, so it mixes over
 * the music. X = 0: off.
 * <p>
 * The setting is read on every new point, so changing it during a recording (e.g. 1 → 0 → 2) takes effect at once.
 */
public class KmBeeper {

    private static final String TAG = KmBeeper.class.getSimpleName();

    private static final int SAMPLE_RATE = 22050;
    private static final double FREQ_HZ = 1000;      // same pitch for all three beeps
    private static final double SOFT = 0.30;         // pip, pip (share of the media volume)
    private static final double LOUD = 0.45;         // piip
    private static final int SHORT_MS = 120;
    private static final int LONG_MS = 280;
    private static final int GAP_MS = 330;
    private static final int FADE_MS = 12;           // no clicks at start/end of a beep

    private static short[] pcm;

    private final Context context;
    private double intervalM = -1;
    private long lastIndex;

    @NonNull
    public static KmBeeper create(@NonNull Context context, double currentDistanceM) {
        KmBeeper b = new KmBeeper(context.getApplicationContext());
        b.refresh(currentDistanceM);
        return b;
    }

    private KmBeeper(Context context) {
        this.context = context;
    }

    static double intervalKm(Context context) {
        String v = PreferenceManager.getDefaultSharedPreferences(context)
                .getString(context.getString(R.string.otrava_beep_km_key), "1");
        if (v == null) return 0;
        try {
            return Math.max(0, Double.parseDouble(v.trim().replace(',', '.')));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** Re-reads the setting; on change, starts counting from the current distance (no beep for passed marks). */
    private void refresh(double totalM) {
        double m = intervalKm(context) * 1000;
        if (m != intervalM) {
            intervalM = m;
            lastIndex = m > 0 ? (long) Math.floor(totalM / m) : 0;
        }
    }

    public void onDistance(double totalM) {
        try {
            refresh(totalM);
            if (intervalM <= 0) return;
            long index = (long) Math.floor(totalM / intervalM);
            if (index > lastIndex) {
                lastIndex = index;
                beep();
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "Beeper failed", e);
        }
    }

    /** pip (120 ms) – pip (120 ms) – piip (280 ms, a bit louder). */
    public static void beep() {
        try {
            short[] data = pcm();
            AudioTrack track = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build())
                    .setAudioFormat(new AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(SAMPLE_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build())
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .setBufferSizeInBytes(data.length * 2)
                    .build();
            track.write(data, 0, data.length);
            track.play();
            long durationMs = data.length * 1000L / SAMPLE_RATE;
            new Handler(Looper.getMainLooper()).postDelayed(() -> {
                try {
                    track.stop();
                } catch (IllegalStateException ignored) {
                }
                track.release();
            }, durationMs + 300);
        } catch (RuntimeException e) {
            Log.w(TAG, "Could not beep", e);
        }
    }

    private static synchronized short[] pcm() {
        if (pcm == null) {
            int total = ms(SHORT_MS + GAP_MS + SHORT_MS + GAP_MS + LONG_MS);
            short[] out = new short[total];
            int pos = tone(out, 0, SHORT_MS, SOFT);
            pos = tone(out, pos + ms(GAP_MS), SHORT_MS, SOFT);
            tone(out, pos + ms(GAP_MS), LONG_MS, LOUD);
            pcm = out;
        }
        return pcm;
    }

    private static int tone(short[] out, int start, int durMs, double amp) {
        int n = ms(durMs), fade = ms(FADE_MS);
        for (int i = 0; i < n && start + i < out.length; i++) {
            double env = Math.min(1, Math.min(i, n - 1 - i) / (double) fade);
            out[start + i] = (short) (Math.sin(2 * Math.PI * FREQ_HZ * i / SAMPLE_RATE) * amp * env * Short.MAX_VALUE);
        }
        return start + n;
    }

    private static int ms(int ms) {
        return ms * SAMPLE_RATE / 1000;
    }
}
