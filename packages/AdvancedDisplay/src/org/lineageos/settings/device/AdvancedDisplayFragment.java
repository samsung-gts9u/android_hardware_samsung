/*
 * Copyright (C) 2017 The LineageOS Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.lineageos.settings.device;

import android.os.Bundle;
import android.provider.Settings;

import androidx.preference.Preference;
import androidx.preference.SwitchPreferenceCompat;

import com.android.settingslib.widget.SettingsBasePreferenceFragment;

import org.lineageos.settings.device.R;

public class AdvancedDisplayFragment extends SettingsBasePreferenceFragment
        implements Preference.OnPreferenceChangeListener {
    private SwitchPreferenceCompat mDisableUdfpsBrightnessAdjustment;

    @Override
    public void onCreatePreferences(Bundle savedInstanceState, String rootKey) {
        setPreferencesFromResource(R.xml.screen_preferences, rootKey);

        mDisableUdfpsBrightnessAdjustment = findPreference(
                Constants.KEY_UDFPS_DISABLE_BRIGHTNESS_ADJUSTMENT);
        if (mDisableUdfpsBrightnessAdjustment != null) {
            final boolean disabled = Settings.System.getInt(getContext().getContentResolver(),
                    Constants.SETTINGS_KEY_UDFPS_DISABLE_BRIGHTNESS_ADJUSTMENT, 0) == 1;
            mDisableUdfpsBrightnessAdjustment.setChecked(disabled);
            mDisableUdfpsBrightnessAdjustment.setOnPreferenceChangeListener(this);
        }
    }

    @Override
    public boolean onPreferenceChange(Preference preference, Object newValue) {
        if (Constants.KEY_UDFPS_DISABLE_BRIGHTNESS_ADJUSTMENT.equals(preference.getKey())) {
            final boolean disabled = (Boolean) newValue;
            return Settings.System.putInt(getContext().getContentResolver(),
                    Constants.SETTINGS_KEY_UDFPS_DISABLE_BRIGHTNESS_ADJUSTMENT, disabled ? 1 : 0);
        }
        return false;
    }
}
