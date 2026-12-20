package de.dennisguse.opentracks.otrava;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.util.Log;

import androidx.annotation.NonNull;

import java.util.Locale;

import de.dennisguse.opentracks.settings.PreferencesUtils;

/**
 * Otrava: "Test" in Settings > Voice announcements. Plays what a kilometre mark sounds like: the pip (if switched on),
 * then a sample voice announcement (1 km in 5:30, the items switched on), with the current volume and speech rate; music/radio is ducked meanwhile.
 */
public final class AnnounceTest {

    private static final String TAG = AnnounceTest.class.getSimpleName();

    private static TextToSpeech tts;

    private AnnounceTest() {
    }

    public static void run(@NonNull Context context) {
        Context app = context.getApplicationContext();
        boolean pip = KmBeeper.enabled(app);
        if (pip) {
            KmBeeper.beep(app);
        }
        long delay = pip ? KmBeeper.DURATION_MS + 300 : 0;
        CharSequence text = de.dennisguse.opentracks.services.announcement.OtravaSample.text(app);

        if (tts != null) {
            tts.shutdown();
        }
        long start = System.currentTimeMillis();
        TextToSpeech[] holder = new TextToSpeech[1];
        holder[0] = new TextToSpeech(app, status -> {
            if (status != TextToSpeech.SUCCESS) {
                Log.w(TAG, "TTS not available: " + status);
                return;
            }
            long wait = Math.max(0, delay - (System.currentTimeMillis() - start));
            new Handler(Looper.getMainLooper()).postDelayed(() -> speak(app, holder[0], text), wait);
        });
        tts = holder[0];
    }

    private static void speak(Context app, TextToSpeech t, CharSequence text) {
        try {
            int lang = t.isLanguageAvailable(Locale.getDefault());
            t.setLanguage(lang == TextToSpeech.LANG_MISSING_DATA || lang == TextToSpeech.LANG_NOT_SUPPORTED
                    ? Locale.ENGLISH : Locale.getDefault());
            t.setSpeechRate(PreferencesUtils.getVoiceSpeedRate());

            AudioManager audioManager = (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
            AudioFocusRequest focus = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build())
                    .build();
            audioManager.requestAudioFocus(focus);
            t.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                @Override
                public void onStart(String id) {
                }

                @Override
                public void onDone(String id) {
                    finish();
                }

                @Override
                public void onError(String id) {
                    finish();
                }

                private void finish() {
                    audioManager.abandonAudioFocusRequest(focus);
                    new Handler(Looper.getMainLooper()).post(() -> {
                        t.shutdown();
                        if (tts == t) tts = null;
                    });
                }
            });

            Bundle params = new Bundle();
            params.putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, KmBeeper.volume(app));
            t.speak(text, TextToSpeech.QUEUE_FLUSH, params, "otrava-test");
        } catch (RuntimeException e) {
            Log.w(TAG, "Test announcement failed", e);
        }
    }
}
