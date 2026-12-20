package de.dennisguse.opentracks.otrava;

import android.content.Context;
import android.content.SharedPreferences;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.preference.PreferenceManager;

import de.dennisguse.opentracks.R;

/**
 * Otrava: "pip – pip – piip" every X km (Settings > Voice announcements, switch "Pip"). All three beeps are the same
 * tone; the third one is a bit longer and a bit louder and marks the new kilometre. Like the voice announcements it
 * ducks the music/radio while it plays; headphones if connected, otherwise the phone speaker.
 * X = 0 or switch off: no beep. Loudness follows the "Announcement volume" slider (also used for the voice).
 * <p>
 * The setting is read on every new point, so changing it during a recording (e.g. 1 → 0 → 2) takes effect at once.
 */
public class KmBeeper {

    private static final String TAG = KmBeeper.class.getSimpleName();

    private static final int SAMPLE_RATE = 22050;
    private static final double FREQ_HZ = 1000;      // same pitch for all three beeps
    private static final double SOFT = 0.67;         // pip, pip (share of the media volume, at 100 %)
    private static final double LOUD = 1.00;         // piip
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

    /** Length of the whole "pip – pip – piip" in ms; a voice announcement starts after it. */
    public static final long DURATION_MS = SHORT_MS + GAP_MS + SHORT_MS + GAP_MS + LONG_MS;

    /** "Announcement volume" slider (Settings > Voice announcements): 0..1 share of the media volume. */
    public static float volume(@NonNull Context context) {
        int v = PreferenceManager.getDefaultSharedPreferences(context)
                .getInt(context.getString(R.string.otrava_voice_volume_key), 90);
        return Math.max(0, Math.min(100, v)) / 100f;
    }

    static boolean enabled(@NonNull Context context) {
        return intervalKm(context) > 0;
    }

    static double intervalKm(Context context) {
        SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(context);
        if (!prefs.getBoolean(context.getString(R.string.otrava_beep_enabled_key), true)) return 0;
        String v = prefs.getString(context.getString(R.string.otrava_beep_km_key), "1");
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

    /**
     * @param play false: only count the mark, no sound.
     * @return true if the beep was played now.
     */
    public boolean onDistance(double totalM, boolean play) {
        try {
            refresh(totalM);
            if (intervalM <= 0) return false;
            long index = (long) Math.floor(totalM / intervalM);
            if (index > lastIndex) {
                lastIndex = index;
                if (play) {
                    beep(context);
                    return true;
                }
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "Beeper failed", e);
        }
        return false;
    }

    /** pip (120 ms) – pip (120 ms) – piip (280 ms, a bit louder); music/radio is ducked meanwhile. */
    public static void beep(@NonNull Context context) {
        try {
            short[] data = pcm();
            AudioAttributes attributes = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build();
            AudioManager audioManager = (AudioManager) context.getApplicationContext().getSystemService(Context.AUDIO_SERVICE);
            AudioFocusRequest focus = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(attributes)
                    .build();
            try {
                audioManager.requestAudioFocus(focus);
            } catch (RuntimeException e) {
                Log.w(TAG, "No audio focus", e);
            }
            AudioTrack track = new AudioTrack.Builder()
                    .setAudioAttributes(attributes)
                    .setAudioFormat(new AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(SAMPLE_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build())
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .setBufferSizeInBytes(data.length * 2)
                    .build();
            track.write(data, 0, data.length);
            track.setVolume(volume(context));
            track.play();
            long durationMs = data.length * 1000L / SAMPLE_RATE;
            new Handler(Looper.getMainLooper()).postDelayed(() -> {
                try {
                    track.stop();
                } catch (IllegalStateException ignored) {
                }
                track.release();
                audioManager.abandonAudioFocusRequest(focus);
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
