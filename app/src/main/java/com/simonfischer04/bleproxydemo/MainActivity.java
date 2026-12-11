package com.simonfischer04.bleproxydemo;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PersistableBundle;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.net.Inet4Address;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public final class MainActivity extends Activity {
    private static final int REQUEST_PERMISSIONS = 1;
    private final Handler main = new Handler(Looper.getMainLooper());

    private TextView message;
    private TextView connectionSummary;
    private TextView diagnosticText;
    private TextView scannerEndpoint;
    private TextView pairingEndpoint;
    private TextView fingerprint;
    private TextView token;
    private Button reveal;
    private Button gateway;
    private Button copySetup;
    private CheckBox filters;
    private boolean showToken;
    private String[] displayedEndpoints;
    private GatewayService.Status lastStatus;
    private GatewayDiagnostics.Snapshot lastDiagnostics;

    private final Runnable refresh = new Runnable() {
        @Override
        public void run() {
            render();
            main.postDelayed(this, 750);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        var scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        var panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        int margin = dp(24);
        panel.setPadding(margin, margin, margin, margin);
        if (Build.VERSION.SDK_INT >= 30) {
            scroll.setOnApplyWindowInsetsListener((view, insets) -> {
                var bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                panel.setPadding(margin + bars.left, margin + bars.top, margin + bars.right, margin + bars.bottom);
                return insets;
            });
        }
        scroll.addView(panel);
        setContentView(scroll);

        TextView title = text(panel, 27, 0);
        title.setText(R.string.app_name);
        title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        message = text(panel, 16, 12);

        filters = new CheckBox(this);
        filters.setText(R.string.pvvx_filters);
        var preferences = getPreferences(MODE_PRIVATE);
        filters.setChecked(preferences.getBoolean(GatewayService.FILTERED, true));
        filters.setOnCheckedChangeListener((button, checked) ->
                preferences.edit().putBoolean(GatewayService.FILTERED, checked).apply());
        panel.addView(filters);

        gateway = new Button(this);
        panel.addView(gateway);
        gateway.setOnClickListener(view -> toggleGateway());

        connectionSummary = text(panel, 14, 8);
        var diagnostics = new Button(this);
        diagnostics.setText(R.string.diagnostics);
        panel.addView(diagnostics);
        diagnostics.setOnClickListener(view -> showDiagnostics());

        scannerEndpoint = detail(panel, R.string.scanner_address);
        copySetup = new Button(this);
        copySetup.setText(R.string.copy_gateway_setup);
        panel.addView(copySetup);
        copySetup.setOnClickListener(view -> copyGatewaySetup());
        pairingEndpoint = detail(panel, R.string.pairing_address);
        fingerprint = detail(panel, R.string.certificate_fingerprint);
        token = detail(panel, R.string.owner_token);
        reveal = new Button(this);
        panel.addView(reveal);
        reveal.setOnClickListener(view -> {
            showToken = !showToken;
            renderToken(GatewayService.status());
        });
        render();
    }

    private TextView detail(LinearLayout panel, int title) {
        TextView heading = text(panel, 14, 20);
        heading.setText(title);
        heading.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        TextView value = text(panel, 16, 5);
        value.setTypeface(Typeface.MONOSPACE);
        value.setTextIsSelectable(true);
        return value;
    }

    private TextView text(LinearLayout panel, int size, int topMargin) {
        TextView view = new TextView(this);
        view.setTextSize(size);
        var layout = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        layout.topMargin = dp(topMargin);
        panel.addView(view, layout);
        return view;
    }

    private void toggleGateway() {
        Intent service = new Intent(this, GatewayService.class);
        if (GatewayService.status().running()) {
            stopService(service);
            return;
        }

        List<String> needed = missingPermissions();
        if (!needed.isEmpty()) {
            if (Build.VERSION.SDK_INT >= 33
                    && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.POST_NOTIFICATIONS);
            }
            requestPermissions(needed.toArray(new String[0]), REQUEST_PERMISSIONS);
        } else {
            startForegroundService(service.putExtra(GatewayService.FILTERED, filters.isChecked()));
        }
    }

    private List<String> missingPermissions() {
        var required = new ArrayList<String>();
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            // Android 12 requires precise and approximate location to be requested together.
            required.add(Manifest.permission.ACCESS_FINE_LOCATION);
            required.add(Manifest.permission.ACCESS_COARSE_LOCATION);
        }
        if (Build.VERSION.SDK_INT >= 31) {
            for (String permission : new String[] {Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT}) {
                if (checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
                    required.add(permission);
                }
            }
        }
        return required;
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode == REQUEST_PERMISSIONS) {
            if (missingPermissions().isEmpty()) {
                toggleGateway();
            } else {
                message.setText(R.string.permission_denied);
            }
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        refresh.run();
    }

    @Override
    protected void onStop() {
        main.removeCallbacks(refresh);
        showToken = false;
        renderToken(GatewayService.status());
        super.onStop();
    }

    private void render() {
        GatewayService.Status state = GatewayService.status();
        if (state != lastStatus) {
            lastStatus = state;
            message.setText(state.message().isEmpty() ? getString(R.string.scanner_not_running) : state.message());
            gateway.setText(state.running() ? R.string.stop_gateway : R.string.start_gateway);
            filters.setEnabled(!state.running());
            fingerprint.setText(state.fingerprint() == null ? "—" : state.fingerprint());
            renderToken(state);
        }

        String host = state.fingerprint() == null ? null : localAddress();
        copySetup.setEnabled(host != null && state.token() != null);
        String scan = host == null ? "—" : host + ":" + LanServers.SCAN_PORT;
        String pair = host == null ? "—" : host + ":" + LanServers.PAIR_PORT;
        if (displayedEndpoints == null || !displayedEndpoints[0].equals(scan) || !displayedEndpoints[1].equals(pair)) {
            displayedEndpoints = new String[] {scan, pair};
            scannerEndpoint.setText(scan);
            pairingEndpoint.setText(pair);
        }
        var details = GatewayService.DIAGNOSTICS.snapshot();
        if (!details.equals(lastDiagnostics)) {
            lastDiagnostics = details;
            connectionSummary.setText(connections(details));
            if (diagnosticText != null) {
                diagnosticText.setText(diagnostics(details));
            }
        }
    }

    private String connections(GatewayDiagnostics.Snapshot details) {
        String none = getString(R.string.no_connection);
        return getString(R.string.connections,
                details.scanner() == null ? none : details.scanner(),
                details.pairingClient() == null ? none : details.pairingClient(),
                details.pairingDevice() == null ? none : details.pairingDevice());
    }

    private String diagnostics(GatewayDiagnostics.Snapshot details) {
        var last = details.lastAdvertisement();
        String advertisement = last == null ? "—" : last.address() + ", " + last.rssi()
                + " dBm, connectable=" + last.connectable() + ", " + last.at();
        return connections(details) + "\n" + getString(R.string.scanner_diagnostics,
                BuildConfig.VERSION_CODE, Build.VERSION.SDK_INT, details.advertisements(), advertisement)
                + "\n\n" + String.join("\n", details.events());
    }

    private void showDiagnostics() {
        var scroll = new ScrollView(this);
        var output = new TextView(this);
        output.setTypeface(Typeface.MONOSPACE);
        output.setTextIsSelectable(true);
        int margin = dp(20);
        output.setPadding(margin, margin, margin, margin);
        output.setText(diagnostics(GatewayService.DIAGNOSTICS.snapshot()));
        scroll.addView(output);
        diagnosticText = output;
        var dialog = new AlertDialog.Builder(this)
                .setTitle(R.string.diagnostics)
                .setView(scroll)
                .setNeutralButton(R.string.copy_diagnostics, (d, which) -> copy(
                        getString(R.string.diagnostics), diagnostics(GatewayService.DIAGNOSTICS.snapshot()),
                        R.string.diagnostics_copied))
                .setPositiveButton(android.R.string.ok, null)
                .create();
        dialog.setOnDismissListener(ignored -> diagnosticText = null);
        dialog.show();
    }

    private void copyGatewaySetup() {
        GatewayService.Status state = GatewayService.status();
        String host = localAddress();
        if (host == null || state.fingerprint() == null || state.token() == null) {
            render();
            return;
        }
        String setup = Wire.gatewaySetup(host + ":" + LanServers.SCAN_PORT, state.fingerprint(), state.token());
        copy(getString(R.string.gateway_setup), setup, R.string.gateway_setup_copied);
        GatewayService.DIAGNOSTICS.event("Gateway setup copied");
    }

    private void copy(String label, String content, int confirmation) {
        ClipData clip = ClipData.newPlainText(label, content);
        var extras = new PersistableBundle();
        extras.putBoolean("android.content.extra.IS_SENSITIVE", true);
        clip.getDescription().setExtras(extras);
        getSystemService(ClipboardManager.class).setPrimaryClip(clip);
        if (Build.VERSION.SDK_INT < 33) {
            Toast.makeText(this, confirmation, Toast.LENGTH_SHORT).show();
        }
    }

    private void renderToken(GatewayService.Status state) {
        boolean visible = showToken && state.token() != null;
        if (visible) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        }
        reveal.setVisibility(state.token() == null ? View.GONE : View.VISIBLE);
        reveal.setText(showToken ? R.string.hide_token : R.string.show_token);
        token.setText(state.token() == null ? "—" : (visible ? state.token() : "••••••••"));
        if (!visible) {
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_SECURE);
        }
    }

    private static String localAddress() {
        try {
            for (var network : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                for (var address : Collections.list(network.getInetAddresses())) {
                    if (address instanceof Inet4Address && address.isSiteLocalAddress()) {
                        return address.getHostAddress();
                    }
                }
            }
        } catch (SocketException ignored) {
            // A LAN address is optional until Wi-Fi or Ethernet connects.
        }
        return null;
    }

    private int dp(int value) {
        return Math.round(getResources().getDisplayMetrics().density * value);
    }
}
