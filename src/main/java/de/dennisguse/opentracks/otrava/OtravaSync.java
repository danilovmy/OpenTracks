package de.dennisguse.opentracks.otrava;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.function.Consumer;

import de.dennisguse.opentracks.data.models.Track;

/**
 * Otrava: "sync saved tracks" for all configured sinks (own server and/or GitHub).
 * Only tracks the target does not have yet are uploaded; the track being recorded is skipped.
 */
public class OtravaSync {

    private static final String TAG = OtravaSync.class.getSimpleName();

    /** Set by TrackRecordingManager while a track is recording. */
    @Nullable
    public static volatile Track.Id recordingTrackId;

    private static volatile boolean running;

    /** Runs in background; result text is delivered on the main thread. */
    public static void start(@NonNull Context context, @NonNull Consumer<String> done) {
        Handler main = new Handler(Looper.getMainLooper());
        if (running) {
            done.accept("Sync is already running");
            return;
        }
        running = true;
        Context app = context.getApplicationContext();
        new Thread(() -> {
            StringBuilder result = new StringBuilder();
            result.append(run("Server", () -> LiveSender.syncSaved(app, recordingTrackId)));
            result.append("\n");
            result.append(run("GitHub", () -> GitHubSink.syncSaved(app, recordingTrackId)));
            running = false;
            String text = result.toString().trim();
            main.post(() -> done.accept(text));
        }, "otrava-sync").start();
    }

    private interface Job {
        int run() throws Exception;
    }

    private static String run(String name, Job job) {
        try {
            int n = job.run();
            return n < 0 ? name + ": not configured" : name + ": " + n + " track(s) uploaded";
        } catch (Exception e) {
            Log.w(TAG, name + " sync failed", e);
            return name + ": error " + e.getMessage();
        }
    }
}
