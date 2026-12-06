package de.dennisguse.opentracks.otrava;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.preference.PreferenceManager;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import de.dennisguse.opentracks.R;
import de.dennisguse.opentracks.data.models.TrackPoint;

/**
 * Otrava: sends every stored TrackPoint (GPS + heart rate) to the Otrava server while recording.
 * Fire-and-forget: no retries, no delivery check. All points stay in the local OpenTracks database anyway.
 * Server API: POST {url}/api/ingest, Authorization: Bearer {token},
 * body {session, device, name, samples:[{t, lat, lon, acc, alt, spd, hr, cad}], ended}.
 */
public class LiveSender {

    private static final String TAG = LiveSender.class.getSimpleName();
    private static final int TIMEOUT_MS = 5000;

    // One background thread; if the network is down the queue is capped and the oldest requests are dropped.
    private static final ThreadPoolExecutor EXECUTOR = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(200), new ThreadPoolExecutor.DiscardOldestPolicy());

    private final Context context;
    private final String session;
    private volatile String name;

    public LiveSender(@NonNull Context context, @NonNull String session, @Nullable String name) {
        this.context = context.getApplicationContext();
        this.session = session;
        this.name = name;
    }

    public void setName(@Nullable String name) {
        this.name = name;
    }

    public void send(@NonNull TrackPoint trackPoint) {
        try {
            JSONObject sample = toSample(trackPoint);
            if (sample.length() <= 1) return; // only a timestamp: nothing useful
            post(new JSONArray().put(sample), false);
        } catch (Exception e) {
            Log.w(TAG, "Could not build sample", e);
        }
    }

    public void sendEnded() {
        post(new JSONArray(), true);
    }

    static JSONObject toSample(TrackPoint tp) throws JSONException {
        JSONObject o = new JSONObject();
        o.put("t", tp.getTime().toEpochMilli());
        if (tp.hasLocation()) {
            o.put("lat", tp.getPosition().latitude());
            o.put("lon", tp.getPosition().longitude());
        }
        if (tp.hasHorizontalAccuracy()) o.put("acc", Math.round(tp.getHorizontalAccuracy().toM()));
        if (tp.hasAltitude()) o.put("alt", Math.round(tp.getAltitude().toM()));
        if (tp.hasSpeed()) o.put("spd", Math.round(tp.getSpeed().speed_mps() * 100) / 100.0);
        if (tp.hasHeartRate()) o.put("hr", Math.round(tp.getHeartRate().getBPM()));
        if (tp.hasCadence()) o.put("cad", Math.round(tp.getCadence().getRPM()));
        return o;
    }

    private void post(JSONArray samples, boolean ended) {
        SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(context);
        if (!prefs.getBoolean(context.getString(R.string.otrava_enabled_key), false)) return;
        String baseUrl = prefs.getString(context.getString(R.string.otrava_url_key), "").trim();
        String token = prefs.getString(context.getString(R.string.otrava_token_key), "").trim();
        if (baseUrl.isEmpty()) return;
        if (baseUrl.endsWith("/")) baseUrl = baseUrl.substring(0, baseUrl.length() - 1);

        final String endpoint = baseUrl + "/api/ingest";
        final String body;
        try {
            JSONObject json = new JSONObject();
            json.put("session", session);
            json.put("device", "opentracks");
            if (name != null) json.put("name", name);
            json.put("samples", samples);
            if (ended) json.put("ended", true);
            body = json.toString();
        } catch (JSONException e) {
            Log.w(TAG, "Could not build request", e);
            return;
        }

        EXECUTOR.execute(() -> {
            HttpURLConnection connection = null;
            try {
                connection = (HttpURLConnection) new URL(endpoint).openConnection();
                connection.setConnectTimeout(TIMEOUT_MS);
                connection.setReadTimeout(TIMEOUT_MS);
                connection.setRequestMethod("POST");
                connection.setDoOutput(true);
                connection.setRequestProperty("Content-Type", "application/json");
                connection.setRequestProperty("Authorization", "Bearer " + token);
                try (OutputStream out = connection.getOutputStream()) {
                    out.write(body.getBytes(StandardCharsets.UTF_8));
                }
                int code = connection.getResponseCode();
                if (code != 200) Log.w(TAG, "Server answered " + code);
            } catch (Exception e) {
                Log.d(TAG, "Send failed (ignored): " + e.getMessage());
            } finally {
                if (connection != null) connection.disconnect();
            }
        });
    }
}
