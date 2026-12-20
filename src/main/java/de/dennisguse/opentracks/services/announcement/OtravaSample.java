package de.dennisguse.opentracks.services.announcement;

import android.content.Context;

import androidx.annotation.NonNull;

import java.time.Instant;
import java.time.ZoneOffset;

import de.dennisguse.opentracks.data.models.Track;
import de.dennisguse.opentracks.sensors.sensorData.SensorDataSet;
import de.dennisguse.opentracks.services.handlers.TrackPointCreator;
import de.dennisguse.opentracks.settings.PreferencesUtils;
import de.dennisguse.opentracks.stats.TrackStatistics;

/** Otrava: a sample voice announcement (1 km in 5:30) with the items switched on in the settings, for "Test". */
public final class OtravaSample {

    private OtravaSample() {
    }

    @NonNull
    public static CharSequence text(@NonNull Context context) {
        Instant stop = Instant.now();
        Instant start = stop.minusSeconds(330);
        TrackStatistics stats = new TrackStatistics(start.toString(), stop.toString(), 1000, 330, 330, 3.5f, null, null);
        Track track = new Track(ZoneOffset.systemDefault().getRules().getOffset(stop));
        track.setTrackStatistics(stats);
        return VoiceAnnouncementUtils.createStatistics(context, track, new SensorDataSet((TrackPointCreator) null),
                PreferencesUtils.getUnitSystem(), false, null, null);
    }
}
