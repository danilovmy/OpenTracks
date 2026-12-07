package de.dennisguse.opentracks.otrava;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Base64;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.preference.PreferenceManager;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import de.dennisguse.opentracks.R;
import de.dennisguse.opentracks.data.ContentProviderUtils;
import de.dennisguse.opentracks.data.TrackPointIterator;
import de.dennisguse.opentracks.data.models.Track;
import de.dennisguse.opentracks.data.models.TrackPoint;
import de.dennisguse.opentracks.stats.TrackStatistics;

/**
 * Otrava: uses a GitHub repository as data sink (no own server needed).
 * <p>
 * Layout on the configured branch (default "data"):
 * <ul>
 * <li>live/active.json – which track is recording now: {id, name, status, start, updated, interval}</li>
 * <li>live/&lt;id&gt;/&lt;n&gt;.json – chunk n (0,1,2…) with the points of the last interval: {id, n, points:[…]}.
 *     Chunks are never modified, so readers can cache them and only probe for chunk n+1.</li>
 * <li>tracks/&lt;id&gt;.json – the finished track with all points and statistics.</li>
 * <li>tracks/index.json – list of finished tracks, newest first.</li>
 * </ul>
 * One commit per interval (GitHub allows about 500 content-creating requests per hour, so the interval is at least 10 s).
 * Points that could not be uploaded stay in memory and go with the next chunk.
 */
public class GitHubSink {

    private static final String TAG = GitHubSink.class.getSimpleName();
    private static final int TIMEOUT_MS = 15000;
    private static final int MIN_INTERVAL_S = 10;
    private static final int MAX_PENDING = 20000;
    private static final String SEQ_KEY = "otravaGhSeq";

    private final Context context;
    private final String id;
    private final String repo;
    private final String branch;
    private final String token;
    private final int intervalS;
    private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor();

    private final List<JSONObject> pending = new ArrayList<>();
    private volatile String name;
    private volatile long startMs = 0;
    private int seq;
    private long backoffUntilMs = 0;
    private boolean announced = false;

    /**
     * @return a sink, or null if the GitHub sink is disabled or not configured.
     */
    @Nullable
    public static GitHubSink create(@NonNull Context context, @NonNull Track track) {
        // Never break recording because of the optional upload.
        try {
            return fromPrefs(context.getApplicationContext(), track);
        } catch (Exception e) {
            Log.e(TAG, "GitHub sink disabled for this track", e);
            return null;
        }
    }

    /** track == null: a client for sync only, no live uploads. */
    @Nullable
    private static GitHubSink fromPrefs(Context app, @Nullable Track track) {
        SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(app);
        if (!prefs.getBoolean(app.getString(R.string.otrava_gh_enabled_key), false)) return null;
        String repo = prefs.getString(app.getString(R.string.otrava_gh_repo_key), "").trim();
        String token = prefs.getString(app.getString(R.string.otrava_gh_token_key), "").trim();
        String branch = prefs.getString(app.getString(R.string.otrava_gh_branch_key), "data").trim();
        int interval;
        try {
            interval = Integer.parseInt(prefs.getString(app.getString(R.string.otrava_gh_interval_key), "15").trim());
        } catch (NumberFormatException e) {
            interval = 15;
        }
        if (!repo.matches("[\\w.-]+/[\\w.-]+") || token.isEmpty()) {
            Log.w(TAG, "GitHub sink enabled but repo/token not configured");
            return null;
        }
        return new GitHubSink(app, track, repo, branch, token, Math.max(MIN_INTERVAL_S, interval));
    }

    private GitHubSink(Context context, @Nullable Track track, String repo, String branch, String token, int intervalS) {
        this.context = context;
        this.repo = repo;
        this.branch = branch;
        this.token = token;
        this.intervalS = intervalS;
        if (track == null) {
            this.id = "";
            executor.shutdown();
            return;
        }
        this.id = track.getUuid().toString();
        this.name = track.getName();
        // A new track has no start time before its first TrackPoint: Track.getStartTime() throws then.
        TrackStatistics st = track.getTrackStatistics();
        if (st != null && st.getStartTime() != null) startMs = st.getStartTime().toEpochMilli();

        // Continue chunk numbering when an interrupted recording is resumed.
        String saved = PreferenceManager.getDefaultSharedPreferences(context).getString(SEQ_KEY, "");
        if (saved.startsWith(id + ":")) {
            try {
                seq = Integer.parseInt(saved.substring(id.length() + 1));
            } catch (NumberFormatException ignored) {
            }
        }
        executor.scheduleWithFixedDelay(this::tick, intervalS, intervalS, TimeUnit.SECONDS);
    }

    public void setName(@Nullable String name) {
        this.name = name;
        announced = false;
    }

    public void send(@NonNull TrackPoint trackPoint) {
        try {
            JSONObject sample = LiveSender.toSample(trackPoint);
            if (sample.length() <= 1) return;
            synchronized (pending) {
                if (startMs == 0) startMs = sample.getLong("t");
                if (pending.size() >= MAX_PENDING) pending.remove(0);
                pending.add(sample);
            }
        } catch (Exception e) {
            Log.w(TAG, "Could not build sample", e);
        }
    }

    /**
     * Uploads the rest, the finished track and the index; then stops.
     */
    public void sendEnded(@NonNull Track.Id trackId) {
        if (executor.isShutdown()) return;
        executor.execute(() -> {
            try {
                backoffUntilMs = 0;
                tick();
                finish(trackId);
            } catch (Exception e) {
                Log.w(TAG, "Finishing track failed", e);
            } finally {
                executor.shutdown();
            }
        });
    }

    /**
     * Uploads what is pending and stops, without marking the track as finished.
     */
    public void close() {
        if (executor.isShutdown()) return;
        executor.execute(this::tick);
        executor.shutdown();
    }

    private void tick() {
        try {
            if (System.currentTimeMillis() < backoffUntilMs) return;
            if (!announced) {
                ensureBranch();
                putJson("live/active.json", activeJson("recording"), "otrava: recording " + shortId());
                announced = true;
            }
            List<JSONObject> batch;
            synchronized (pending) {
                if (pending.isEmpty()) return;
                batch = new ArrayList<>(pending);
            }
            JSONObject chunk = new JSONObject();
            chunk.put("id", id);
            chunk.put("n", seq);
            chunk.put("points", new JSONArray(batch));
            int code = put("live/" + id + "/" + seq + ".json", chunk.toString(), null, "otrava: " + shortId() + " #" + seq);
            if (code == 200 || code == 201 || code == 422) {
                // 422: chunk already exists (earlier request timed out after success) – readers de-duplicate by time.
                synchronized (pending) {
                    pending.subList(0, Math.min(batch.size(), pending.size())).clear();
                }
                seq++;
                PreferenceManager.getDefaultSharedPreferences(context).edit().putString(SEQ_KEY, id + ":" + seq).apply();
            }
        } catch (RateLimitException e) {
            backoffUntilMs = System.currentTimeMillis() + 60_000;
        } catch (Exception e) {
            Log.d(TAG, "Upload failed (will retry): " + e.getMessage());
        }
    }

    private void finish(Track.Id trackId) throws Exception {
        ContentProviderUtils cpu = new ContentProviderUtils(context);
        Track track = cpu.getTrack(trackId);
        if (track == null) return;
        if (track.getName() != null) name = track.getName();

        List<JSONObject> added = new ArrayList<>();
        added.add(uploadTrack(cpu, track, "finished"));
        mergeIndex(added);

        JSONObject active = activeJson("finished");
        active.put("file", "tracks/" + id + ".json");
        putJson("live/active.json", active, "otrava: finished " + shortId());
    }

    /** Uploads tracks/&lt;uuid&gt;.json with all points; returns the summary for the index. */
    private JSONObject uploadTrack(ContentProviderUtils cpu, Track track, String what) throws Exception {
        String uuid = track.getUuid().toString();
        JSONArray points = new JSONArray();
        try (TrackPointIterator it = cpu.getTrackPointLocationIterator(track.getId(), null)) {
            while (it.hasNext()) {
                JSONObject s = LiveSender.toSample(it.next());
                if (s.length() > 1) points.put(s);
            }
        }
        JSONObject summary = summary(track);
        JSONObject full = new JSONObject(summary.toString());
        full.put("points", points);
        putJson("tracks/" + uuid + ".json", full, "otrava: track " + uuid.substring(0, 8) + " " + what);
        return summary;
    }

    /** Adds/replaces entries in tracks/index.json (one commit), newest first. */
    private void mergeIndex(List<JSONObject> added) throws Exception {
        if (added.isEmpty()) return;
        Remote index = get("tracks/index.json");
        JSONArray old = index != null ? new JSONArray(index.content) : new JSONArray();
        java.util.Map<String, JSONObject> byId = new java.util.LinkedHashMap<>();
        for (int i = 0; i < old.length(); i++) {
            JSONObject e = old.optJSONObject(i);
            if (e != null) byId.put(e.optString("id"), e);
        }
        for (JSONObject e : added) byId.put(e.optString("id"), e);
        List<JSONObject> all = new ArrayList<>(byId.values());
        all.sort((x, y) -> Long.compare(y.optLong("start"), x.optLong("start")));
        put("tracks/index.json", new JSONArray(all).toString(1), index != null ? index.sha : null,
                "otrava: index (" + added.size() + " added)");
    }

    /**
     * Sync: uploads every saved track (also imported ones) that is not yet in tracks/index.json.
     * Blocking: call from a background thread.
     *
     * @return number of uploaded tracks, or -1 if the GitHub sink is not configured.
     */
    public static int syncSaved(@NonNull Context context, @Nullable Track.Id skip) throws Exception {
        Context app = context.getApplicationContext();
        GitHubSink c = fromPrefs(app, null);
        if (c == null) return -1;
        c.ensureBranch();
        java.util.Set<String> have = new java.util.HashSet<>();
        Remote index = c.get("tracks/index.json");
        if (index != null) {
            JSONArray arr = new JSONArray(index.content);
            for (int i = 0; i < arr.length(); i++) have.add(arr.getJSONObject(i).optString("id"));
        }
        ContentProviderUtils cpu = new ContentProviderUtils(app);
        List<JSONObject> added = new ArrayList<>();
        try {
            for (Track track : cpu.getTracks()) {
                if (track.getId().equals(skip) || have.contains(track.getUuid().toString())) continue;
                added.add(c.uploadTrack(cpu, track, "synced"));
                Thread.sleep(1000); // stay far below GitHub's secondary rate limits
            }
        } finally {
            c.mergeIndex(added); // also when stopped by an error: keep what is uploaded
        }
        return added.size();
    }

    private JSONObject summary(Track track) throws JSONException {
        String uuid = track.getUuid().toString();
        JSONObject o = new JSONObject();
        o.put("id", uuid);
        String n = track.getName() != null ? track.getName() : (uuid.equals(id) ? name : null);
        if (n != null) o.put("name", n);
        if (track.getActivityTypeLocalized() != null) o.put("activity", track.getActivityTypeLocalized());
        o.put("file", "tracks/" + uuid + ".json");
        TrackStatistics st = track.getTrackStatistics();
        if (st != null) {
            if (st.getStartTime() != null) o.put("start", st.getStartTime().toEpochMilli());
            if (st.getStopTime() != null) o.put("end", st.getStopTime().toEpochMilli());
            o.put("distance_m", Math.round(st.getTotalDistance().toM()));
            o.put("duration_s", st.getTotalTime().getSeconds());
            o.put("moving_s", st.getMovingTime().getSeconds());
            if (st.getMaxSpeed() != null) o.put("max_speed_mps", Math.round(st.getMaxSpeed().speed_mps() * 100) / 100.0);
            if (st.hasAverageHeartRate()) o.put("avg_hr", Math.round(st.getAverageHeartRate().getBPM()));
            if (st.getTotalAltitudeGain() != null) o.put("gain_m", Math.round(st.getTotalAltitudeGain()));
            if (st.getTotalAltitudeLoss() != null) o.put("loss_m", Math.round(st.getTotalAltitudeLoss()));
        }
        return o;
    }

    private JSONObject activeJson(String status) throws JSONException {
        JSONObject o = new JSONObject();
        o.put("id", id);
        if (name != null) o.put("name", name);
        o.put("status", status);
        if (startMs != 0) o.put("start", startMs);
        o.put("updated", System.currentTimeMillis());
        o.put("interval", intervalS);
        o.put("chunks", "live/" + id + "/");
        return o;
    }

    private String shortId() {
        return id.substring(0, 8);
    }

    // ---- GitHub contents API ----

    private static class Remote {
        final String sha;
        final String content;

        Remote(String sha, String content) {
            this.sha = sha;
            this.content = content;
        }
    }

    private static class RateLimitException extends Exception {
    }

    private boolean branchChecked = false;

    /** Creates the data branch from the default branch if it does not exist yet (fresh fork / new repo). */
    private void ensureBranch() throws Exception {
        if (branchChecked) return;
        String base = "https://api.github.com/repos/" + repo;
        HttpURLConnection c = open(base + "/branches/" + branch, "GET");
        int code;
        try {
            code = c.getResponseCode();
            checkRateLimit(c, code);
        } finally {
            c.disconnect();
        }
        if (code == 404) {
            c = open(base, "GET");
            String sha;
            try {
                if (c.getResponseCode() != 200) throw new Exception("repo " + repo + " -> " + c.getResponseCode());
                String def = new JSONObject(read(c.getInputStream())).getString("default_branch");
                c.disconnect();
                c = open(base + "/git/ref/heads/" + def, "GET");
                if (c.getResponseCode() != 200) throw new Exception("ref " + def + " -> " + c.getResponseCode());
                sha = new JSONObject(read(c.getInputStream())).getJSONObject("object").getString("sha");
            } finally {
                c.disconnect();
            }
            c = open(base + "/git/refs", "POST");
            try {
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json");
                try (OutputStream out = c.getOutputStream()) {
                    out.write(new JSONObject().put("ref", "refs/heads/" + branch).put("sha", sha).toString().getBytes(StandardCharsets.UTF_8));
                }
                int created = c.getResponseCode();
                if (created != 201 && created != 422) throw new Exception("create branch " + branch + " -> " + created);
                Log.i(TAG, "Created branch " + branch);
            } finally {
                c.disconnect();
            }
        } else if (code != 200) {
            throw new Exception("branch " + branch + " -> " + code);
        }
        branchChecked = true;
    }

    private String api(String path) {
        return "https://api.github.com/repos/" + repo + "/contents/" + path;
    }

    /** Creates or overwrites a file (fetches the current sha first). */
    private void putJson(String path, JSONObject json, String message) throws Exception {
        Remote current = get(path);
        int code = put(path, json.toString(), current != null ? current.sha : null, message);
        if (code == 409 || code == 422) { // sha changed meanwhile: retry once
            current = get(path);
            put(path, json.toString(), current != null ? current.sha : null, message);
        }
    }

    @Nullable
    private Remote get(String path) throws Exception {
        HttpURLConnection c = open(api(path) + "?ref=" + branch, "GET");
        try {
            int code = c.getResponseCode();
            if (code == 404) return null;
            checkRateLimit(c, code);
            if (code != 200) throw new Exception("GET " + path + " -> " + code);
            JSONObject o = new JSONObject(read(c.getInputStream()));
            String content = new String(Base64.decode(o.optString("content", ""), Base64.DEFAULT), StandardCharsets.UTF_8);
            return new Remote(o.getString("sha"), content);
        } finally {
            c.disconnect();
        }
    }

    private int put(String path, String content, @Nullable String sha, String message) throws Exception {
        JSONObject body = new JSONObject();
        body.put("message", message);
        body.put("branch", branch);
        body.put("content", Base64.encodeToString(content.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP));
        if (sha != null) body.put("sha", sha);

        HttpURLConnection c = open(api(path), "PUT");
        try {
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            try (OutputStream out = c.getOutputStream()) {
                out.write(body.toString().getBytes(StandardCharsets.UTF_8));
            }
            int code = c.getResponseCode();
            checkRateLimit(c, code);
            if (code != 200 && code != 201) Log.w(TAG, "PUT " + path + " -> " + code);
            return code;
        } finally {
            c.disconnect();
        }
    }

    private HttpURLConnection open(String url, String method) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(TIMEOUT_MS);
        c.setReadTimeout(TIMEOUT_MS);
        c.setRequestMethod(method);
        c.setRequestProperty("Accept", "application/vnd.github+json");
        c.setRequestProperty("X-GitHub-Api-Version", "2022-11-28");
        c.setRequestProperty("Authorization", "Bearer " + token);
        c.setRequestProperty("User-Agent", "otrava-opentracks");
        return c;
    }

    private static void checkRateLimit(HttpURLConnection c, int code) throws RateLimitException {
        if (code == 429 || (code == 403 && ("0".equals(c.getHeaderField("x-ratelimit-remaining")) || c.getHeaderField("retry-after") != null))) {
            Log.w(TAG, "GitHub rate limit hit, pausing uploads for 60 s");
            throw new RateLimitException();
        }
    }

    private static String read(InputStream in) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        return bos.toString("UTF-8");
    }
}
