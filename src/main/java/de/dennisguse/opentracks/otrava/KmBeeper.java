package de.dennisguse.opentracks.otrava;

import android.content.Context;
import android.media.AudioManager;
import android.media.ToneGenerator;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.preference.PreferenceManager;

import de.dennisguse.opentracks.R;

/**
 * Otrava: "pip – pip – piiip" in the headphones every X km (Settings > Recording); the long third beep marks the
 * new kilometre. Uses the music stream, so it plays over the music in headphones. X = 0: off.
 */
public class KmBeeper {

    private static final String TAG = KmBeeper.class.getSimpleName();

    private final double intervalM;
    private long lastIndex;

    /** @return a beeper, or null if the setting is off. */
    @Nullable
    public static KmBeeper create(@NonNull Context context, double currentDistanceM) {
        try {
            double km = intervalKm(context);
            return km > 0 ? new KmBeeper(km * 1000, currentDistanceM) : null;
        } catch (Exception e) {
            Log.w(TAG, "Beeper disabled", e);
            return null;
        }
    }

    static double intervalKm(Context context) {
        String v = PreferenceManager.getDefaultSharedPreferences(context)
                .getString(context.getString(R.string.otrava_beep_km_key), "1").trim().replace(',', '.');
        try {
            return Math.max(0, Double.parseDouble(v));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private KmBeeper(double intervalM, double currentDistanceM) {
        this.intervalM = intervalM;
        this.lastIndex = (long) Math.floor(currentDistanceM / intervalM); // resumed track: no beep for passed marks
    }

    public void onDistance(double totalM) {
        long index = (long) Math.floor(totalM / intervalM);
        if (index > lastIndex) {
            lastIndex = index;
            beep();
        }
    }

    /** pip (150 ms) – pip (150 ms) – piiip (700 ms). */
    public static void beep() {
        try {
            ToneGenerator tg = new ToneGenerator(AudioManager.STREAM_MUSIC, 100);
            Handler h = new Handler(Looper.getMainLooper());
            tg.startTone(ToneGenerator.TONE_PROP_BEEP, 150);
            h.postDelayed(() -> tg.startTone(ToneGenerator.TONE_PROP_BEEP, 150), 450);
            h.postDelayed(() -> tg.startTone(ToneGenerator.TONE_CDMA_HIGH_L, 700), 900);
            h.postDelayed(tg::release, 1800);
        } catch (RuntimeException e) {
            Log.w(TAG, "Could not beep", e);
        }
    }
}
