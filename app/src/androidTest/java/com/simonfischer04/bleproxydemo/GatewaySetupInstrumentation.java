package com.simonfischer04.bleproxydemo;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Base64;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** Reads the actual clipboard while the installed gateway app is in the foreground. */
public final class GatewaySetupInstrumentation extends Instrumentation {
    @Override
    public void onCreate(Bundle arguments) {
        super.onCreate(arguments);
        start();
    }

    @Override
    public void onStart() {
        var result = new Bundle();
        try {
            var intent = new Intent(getTargetContext(), MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            Activity activity = startActivitySync(intent);
            clickWhenEnabled(activity, R.string.start_gateway);
            var setup = new AtomicReference<CharSequence>();
            ClipboardManager clipboard = activity.getSystemService(ClipboardManager.class);
            var emptyClip = ClipData.newPlainText("", "");
            runOnMainSync(() -> clipboard.setPrimaryClip(emptyClip));
            clickWhenEnabled(activity, R.string.copy_gateway_setup);
            runOnMainSync(() -> {
                ClipData clip = clipboard.getPrimaryClip();
                if (clip != null && clip.getItemCount() == 1) {
                    setup.set(clip.getItemAt(0).getText());
                }
                clipboard.setPrimaryClip(emptyClip);
            });
            if (setup.get() == null || setup.get().length() == 0) {
                throw new IllegalStateException("Copy setup did not set the clipboard");
            }
            result.putString("setupBase64", Base64.encodeToString(
                    setup.get().toString().getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP));
            finish(Activity.RESULT_OK, result);
        } catch (RuntimeException error) {
            result.putString("error", error.getMessage());
            finish(Activity.RESULT_CANCELED, result);
        }
    }

    private void clickWhenEnabled(Activity activity, int label) {
        String text = activity.getString(label);
        long deadline = SystemClock.elapsedRealtime() + 30_000;
        var clicked = new AtomicBoolean();
        while (SystemClock.elapsedRealtime() < deadline) {
            runOnMainSync(() -> {
                if (!activity.hasWindowFocus()) {
                    return;
                }
                Button button = findButton(activity.getWindow().getDecorView(), text);
                if (button != null && button.isEnabled()) {
                    clicked.set(button.performClick());
                }
            });
            if (clicked.get()) {
                return;
            }
            SystemClock.sleep(100);
        }
        throw new IllegalStateException("Could not click " + text);
    }

    private static Button findButton(View view, String text) {
        if (view instanceof Button button && text.contentEquals(button.getText())) {
            return button;
        }
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                Button button = findButton(group.getChildAt(i), text);
                if (button != null) {
                    return button;
                }
            }
        }
        return null;
    }
}
