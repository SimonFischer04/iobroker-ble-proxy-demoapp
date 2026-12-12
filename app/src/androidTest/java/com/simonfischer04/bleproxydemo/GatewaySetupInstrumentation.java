package com.simonfischer04.bleproxydemo;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.os.Bundle;
import android.util.Base64;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Reads the clipboard in the gateway app's foreground process during the emulator test. */
public final class GatewaySetupInstrumentation extends Instrumentation {
    @Override
    public void onCreate(Bundle arguments) {
        super.onCreate(arguments);
        start();
    }

    @Override
    public void onStart() {
        var setup = new AtomicReference<CharSequence>();
        var copied = new CountDownLatch(1);
        ClipboardManager clipboard = getTargetContext().getSystemService(ClipboardManager.class);
        ClipboardManager.OnPrimaryClipChangedListener listener = () -> {
            ClipData clip = clipboard.getPrimaryClip();
            if (clip != null && clip.getItemCount() == 1) {
                CharSequence text = clip.getItemAt(0).getText();
                if (text != null && text.length() != 0 && setup.compareAndSet(null, text)) {
                    copied.countDown();
                }
            }
        };
        runOnMainSync(() -> clipboard.addPrimaryClipChangedListener(listener));
        var status = new Bundle();
        status.putString("clipboardReady", "true");
        sendStatus(1, status);
        var result = new Bundle();
        try {
            if (!copied.await(90, TimeUnit.SECONDS)) {
                result.putString("error", "Copy setup did not set the clipboard");
                finish(Activity.RESULT_CANCELED, result);
                return;
            }
            result.putString("setupBase64", Base64.encodeToString(
                    setup.get().toString().getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP));
            finish(Activity.RESULT_OK, result);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            result.putString("error", "Clipboard test interrupted");
            finish(Activity.RESULT_CANCELED, result);
        }
    }
}
