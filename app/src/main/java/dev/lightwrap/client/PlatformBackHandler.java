package dev.lightwrap.client;

import android.annotation.TargetApi;
import android.app.Activity;
import android.os.Build;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;

/**
 * API-33-only adapter for modern system Back dispatch. Kept separate from
 * MainActivity so devices below API 33 do not resolve android.window classes.
 */
@TargetApi(Build.VERSION_CODES.TIRAMISU)
final class PlatformBackHandler {
    private final Activity activity;
    private final OnBackInvokedCallback callback;
    private boolean registered;

    PlatformBackHandler(Activity activity, Runnable action) {
        if (activity == null || action == null) throw new IllegalArgumentException();
        this.activity = activity;
        this.callback = action::run;
        activity.getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                callback
        );
        registered = true;
    }

    void unregister() {
        if (!registered) return;
        registered = false;
        activity.getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(callback);
    }
}
