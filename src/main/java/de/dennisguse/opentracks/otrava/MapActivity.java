package de.dennisguse.opentracks.otrava;

import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;
import androidx.preference.PreferenceManager;

import org.osmdroid.config.Configuration;
import org.osmdroid.tileprovider.tilesource.TileSourceFactory;
import org.osmdroid.util.BoundingBox;
import org.osmdroid.util.GeoPoint;
import org.osmdroid.views.CustomZoomButtonsController;
import org.osmdroid.views.MapView;
import org.osmdroid.views.overlay.Marker;
import org.osmdroid.views.overlay.Polyline;

import java.util.ArrayList;
import java.util.List;

import de.dennisguse.opentracks.BuildConfig;
import de.dennisguse.opentracks.data.ContentProviderUtils;
import de.dennisguse.opentracks.data.TrackPointIterator;
import de.dennisguse.opentracks.data.models.Track;
import de.dennisguse.opentracks.data.models.TrackPoint;

/**
 * Otrava: built-in map (osmdroid + OpenStreetMap tiles) instead of the external OSMDashboard app.
 * Shows one or more tracks; while recording it refreshes every few seconds and follows the current position.
 */
public class MapActivity extends AppCompatActivity {

    private static final String EXTRA_TRACK_IDS = "otrava_track_ids";
    private static final String EXTRA_RECORDING = "otrava_recording";
    private static final long REFRESH_MS = 3000;
    private static final int[] COLORS = {0xFFE53935, 0xFF1E88E5, 0xFF43A047, 0xFF8E24AA, 0xFFFB8C00};

    public static void start(Context context, boolean isRecording, Track.Id... trackIds) {
        long[] ids = new long[trackIds.length];
        for (int i = 0; i < trackIds.length; i++) ids[i] = trackIds[i].id();
        context.startActivity(new Intent(context, MapActivity.class)
                .putExtra(EXTRA_TRACK_IDS, ids)
                .putExtra(EXTRA_RECORDING, isRecording));
    }

    private static class TrackLayer {
        final Track.Id trackId;
        final int color;
        final List<Polyline> lines = new ArrayList<>();
        Polyline current;
        long lastPointId = -1;
        TrackLayer(Track.Id trackId, int color) {
            this.trackId = trackId;
            this.color = color;
        }
    }

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final List<TrackLayer> layers = new ArrayList<>();
    private ContentProviderUtils contentProviderUtils;
    private MapView map;
    private Marker positionMarker;
    private TextView info;
    private boolean recording;
    private boolean firstLoad = true;

    private final Runnable refresh = new Runnable() {
        @Override
        public void run() {
            loadNewPoints();
            handler.postDelayed(this, REFRESH_MS);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Configuration.getInstance().load(this, PreferenceManager.getDefaultSharedPreferences(this));
        Configuration.getInstance().setUserAgentValue(BuildConfig.APPLICATION_ID + "/" + BuildConfig.VERSION_NAME);
        // Android 10+ (scoped storage): osmdroid's default cache on external storage is not writable,
        // then no tiles are shown. Use app-private folders instead.
        java.io.File base = new java.io.File(getFilesDir(), "osmdroid");
        java.io.File tiles = new java.io.File(getCacheDir(), "osmdroid-tiles");
        base.mkdirs();
        tiles.mkdirs();
        Configuration.getInstance().setOsmdroidBasePath(base);
        Configuration.getInstance().setOsmdroidTileCache(tiles);

        recording = getIntent().getBooleanExtra(EXTRA_RECORDING, false);
        if (recording) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        contentProviderUtils = new ContentProviderUtils(this);
        long[] ids = getIntent().getLongArrayExtra(EXTRA_TRACK_IDS);
        if (ids != null) {
            for (int i = 0; i < ids.length; i++) layers.add(new TrackLayer(new Track.Id(ids[i]), COLORS[i % COLORS.length]));
        }

        FrameLayout root = new FrameLayout(this);
        map = new MapView(this);
        map.setTileSource(TileSourceFactory.MAPNIK);
        map.setMultiTouchControls(true);
        map.getZoomController().setVisibility(CustomZoomButtonsController.Visibility.SHOW_AND_FADEOUT);
        map.getController().setZoom(15.0);
        root.addView(map, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        info = new TextView(this);
        info.setTextColor(Color.WHITE);
        info.setBackgroundColor(0xAA000000);
        info.setTextSize(18);
        int pad = (int) (8 * getResources().getDisplayMetrics().density);
        info.setPadding(pad * 2, pad, pad * 2, pad);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        lp.topMargin = pad * 2;
        root.addView(info, lp);

        TextView attribution = new TextView(this);
        attribution.setText("© OpenStreetMap contributors");
        attribution.setTextSize(10);
        attribution.setBackgroundColor(0x88FFFFFF);
        attribution.setTextColor(Color.BLACK);
        root.addView(attribution, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM | Gravity.END));

        setContentView(root);

        positionMarker = new Marker(map);
        positionMarker.setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_BOTTOM);
        positionMarker.setEnabled(false);
        map.getOverlays().add(positionMarker);

        loadNewPoints();
    }

    private void loadNewPoints() {
        GeoPoint lastPosition = null;
        TrackPoint lastWithHr = null;
        boolean changed = false;

        for (TrackLayer layer : layers) {
            TrackPoint.Id start = layer.lastPointId < 0 ? null : new TrackPoint.Id(layer.lastPointId + 1);
            try (TrackPointIterator it = contentProviderUtils.getTrackPointLocationIterator(layer.trackId, start)) {
                while (it.hasNext()) {
                    TrackPoint tp = it.next();
                    if (tp.getId() != null) layer.lastPointId = tp.getId().id();
                    if (tp.hasHeartRate()) lastWithHr = tp;

                    boolean segmentStart = tp.getType() == TrackPoint.Type.SEGMENT_START_MANUAL
                            || tp.getType() == TrackPoint.Type.SEGMENT_START_AUTOMATIC;
                    if (segmentStart || tp.isSegmentManualEnd()) layer.current = null;
                    if (!tp.hasLocation()) continue;

                    if (layer.current == null) {
                        layer.current = new Polyline(map);
                        layer.current.getOutlinePaint().setColor(layer.color);
                        layer.current.getOutlinePaint().setStrokeWidth(10f);
                        layer.lines.add(layer.current);
                        map.getOverlays().add(0, layer.current);
                    }
                    GeoPoint p = new GeoPoint(tp.getPosition().latitude(), tp.getPosition().longitude());
                    layer.current.addPoint(p);
                    lastPosition = p;
                    changed = true;
                }
            } catch (Exception ignored) {
                // track deleted or DB busy: try again on next refresh
            }
        }

        if (lastWithHr != null) {
            info.setText("♥ " + Math.round(lastWithHr.getHeartRate().getBPM()));
            info.setVisibility(TextView.VISIBLE);
        } else if (info.getText().length() == 0) {
            info.setVisibility(TextView.GONE);
        }

        if (!changed) return;

        if (recording && lastPosition != null) {
            positionMarker.setPosition(lastPosition);
            positionMarker.setEnabled(true);
        }

        if (firstLoad) {
            firstLoad = false;
            List<GeoPoint> all = new ArrayList<>();
            for (TrackLayer l : layers) for (Polyline pl : l.lines) all.addAll(pl.getActualPoints());
            if (recording && lastPosition != null) {
                map.getController().setZoom(17.0);
                map.getController().setCenter(lastPosition);
            } else if (all.size() > 1) {
                BoundingBox box = BoundingBox.fromGeoPointsSafe(all);
                map.post(() -> map.zoomToBoundingBox(box.increaseByScale(1.2f), false));
            } else if (all.size() == 1) {
                map.getController().setCenter(all.get(0));
            }
        } else if (recording && lastPosition != null) {
            map.getController().animateTo(lastPosition);
        }
        map.invalidate();
    }

    @Override
    protected void onResume() {
        super.onResume();
        map.onResume();
        if (recording) handler.postDelayed(refresh, REFRESH_MS);
    }

    @Override
    protected void onPause() {
        handler.removeCallbacks(refresh);
        map.onPause();
        super.onPause();
    }
}
