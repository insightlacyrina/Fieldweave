package com.fieldweave.android.playback;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.audiofx.AudioEffect;
import android.os.Process;

/** A player explicitly opened our equalizer panel via startActivityForResult. */
public record PlayerLink(String packageName, int uid, int sessionId) {
    public static PlayerLink from(Activity activity) {
        Intent intent = activity.getIntent();
        if (!AudioEffect.ACTION_DISPLAY_AUDIO_EFFECT_CONTROL_PANEL.equals(intent.getAction())) return null;
        // Never trust an EXTRA_PACKAGE_NAME or an arbitrary session passed to the launcher.
        String caller = activity.getCallingPackage();
        int session = intent.getIntExtra(AudioEffect.EXTRA_AUDIO_SESSION, 0);
        if (caller == null || session <= 0 || intent.getIntExtra(AudioEffect.EXTRA_CONTENT_TYPE,
                AudioEffect.CONTENT_TYPE_MUSIC) == AudioEffect.CONTENT_TYPE_VOICE) return null;
        try {
            int uid = activity.getPackageManager().getPackageUid(caller, 0);
            if (uid >= Process.FIRST_APPLICATION_UID && uid != Process.myUid()) {
                return new PlayerLink(caller, uid, session);
            }
        } catch (PackageManager.NameNotFoundException ignored) {
            // Without a verifiable calling application, only ordinary monitoring is offered.
        }
        return null;
    }
}
