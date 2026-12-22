package studio.minigames.codexremote;

import android.app.*;
import android.content.*;
import android.media.*;
import android.net.Uri;
import android.provider.Settings;

final class Alerts {
    private final NotificationManager manager;
    private final SharedPreferences options;
    private static final String SOUND = "done", SILENT = "done_silent";

    Alerts(Context c) {
        manager = c.getSystemService(NotificationManager.class);
        options = c.getSharedPreferences("alerts", 0);
        NotificationChannel audible = new NotificationChannel(SOUND, "完成与授权", NotificationManager.IMPORTANCE_HIGH);
        audible.setSound(Settings.System.DEFAULT_NOTIFICATION_URI,
                new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION).build());
        manager.createNotificationChannel(audible);
        NotificationChannel quiet = new NotificationChannel(SILENT, "完成与授权（静音）", NotificationManager.IMPORTANCE_LOW);
        quiet.setSound(null, null);
        quiet.enableVibration(false);
        manager.createNotificationChannel(quiet);
    }

    boolean sound() { return options.getBoolean("sound", true); }
    String channel() { return sound() ? SOUND : SILENT; }
    boolean allowed() { return manager.areNotificationsEnabled(); }
    boolean blocked() { return manager.getNotificationChannel(channel()).getImportance() == NotificationManager.IMPORTANCE_NONE; }
    boolean enabled() { return options.getBoolean("enabled", true) && allowed() && !blocked(); }
    boolean muted() {
        NotificationChannel ch = manager.getNotificationChannel(SOUND);
        return ch.getImportance() < NotificationManager.IMPORTANCE_DEFAULT || ch.getSound() == null;
    }
    void set(boolean soundSwitch, boolean on) {
        options.edit().putBoolean(soundSwitch ? "sound" : "enabled", on).apply();
    }
    Intent settings(Context c) {
        boolean channelSettings = allowed() && (blocked() || sound());
        Intent i = new Intent(channelSettings ? Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS : Settings.ACTION_APP_NOTIFICATION_SETTINGS);
        i.putExtra(Settings.EXTRA_APP_PACKAGE, c.getPackageName());
        if (channelSettings) i.putExtra(Settings.EXTRA_CHANNEL_ID, channel());
        return i;
    }

    // An open chat needs the same system tone, but no banner or unread notification.
    void chime(Context c) {
        if (!sound() || muted()) return;
        Uri uri = manager.getNotificationChannel(SOUND).getSound();
        try {
            Ringtone tone = RingtoneManager.getRingtone(c, uri);
            if (tone != null) tone.play();
        } catch (SecurityException ignored) { /* A custom system tone may no longer be readable. */ }
    }
}
