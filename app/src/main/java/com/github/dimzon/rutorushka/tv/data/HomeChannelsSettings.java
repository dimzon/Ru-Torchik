package com.github.dimzon.rutorushka.tv.data;

import android.content.Context;
import android.content.SharedPreferences;

/** User preference for Android TV home recommendations. */
public final class HomeChannelsSettings {
    private static final String PREFERENCES_NAME = "home_channels_settings";
    private static final String KEY_ENABLED = "home_channels_enabled";

    private HomeChannelsSettings() {
    }

    public static boolean isEnabled(Context context) {
        return preferences(context).getBoolean(KEY_ENABLED, true);
    }

    public static void setEnabled(Context context, boolean enabled) {
        preferences(context).edit().putBoolean(KEY_ENABLED, enabled).apply();
    }

    private static SharedPreferences preferences(Context context) {
        return context.getApplicationContext().getSharedPreferences(
                PREFERENCES_NAME, Context.MODE_PRIVATE);
    }
}
