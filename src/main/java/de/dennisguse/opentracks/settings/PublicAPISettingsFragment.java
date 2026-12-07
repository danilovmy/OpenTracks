package de.dennisguse.opentracks.settings;

import android.os.Bundle;

import androidx.preference.Preference;
import androidx.preference.PreferenceFragmentCompat;

import de.dennisguse.opentracks.otrava.OtravaSync;

import de.dennisguse.opentracks.BuildConfig;
import de.dennisguse.opentracks.R;

public class PublicAPISettingsFragment extends PreferenceFragmentCompat {

    @Override
    public void onCreatePreferences(Bundle savedInstanceState, String rootKey) {
        addPreferencesFromResource(R.xml.settings_public_api);

        // Otrava: upload saved/imported tracks to the configured sinks.
        Preference sync = findPreference(getString(R.string.otrava_sync_key));
        if (sync != null) {
            sync.setOnPreferenceClickListener(p -> {
                p.setEnabled(false);
                p.setSummary(R.string.otrava_sync_running);
                OtravaSync.start(requireContext(), result -> {
                    p.setEnabled(true);
                    p.setSummary(result);
                });
                return true;
            });
        }
    }

    @Override
    public void onStart() {
        super.onStart();
        ((SettingsActivity) getActivity()).getSupportActionBar().setTitle(R.string.settings_api_title);
        findPreference(getString(R.string.publicapi_package_key))
                .setSummary(BuildConfig.APPLICATION_ID);
    }
}
