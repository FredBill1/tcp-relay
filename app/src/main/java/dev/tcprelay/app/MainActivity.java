package dev.tcprelay.app;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import dev.tcprelay.core.AddressPool;

public final class MainActivity extends Activity {
    private static final int NOTICE_PERMISSION = 1;
    private static final int NUMBER = InputType.TYPE_CLASS_NUMBER;
    private static final int IP_TEXT = InputType.TYPE_CLASS_TEXT
            | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD;

    private final List<View> inputs = new ArrayList<>();
    private final Consumer<RelayService.Status> observeStatus = this::renderStatus;
    private EditText listenIp;
    private EditText listenPort;
    private EditText targetPort;
    private EditText addresses;
    private EditText retries;
    private EditText timeout;
    private Switch perAddress;
    private Switch race;
    private TextView currentStatus;
    private TextView counts;
    private Button action;
    private RelayService.Phase phase = RelayService.Phase.STOPPED;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        RelaySettings settings = RelaySettings.load(this);
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setClipToPadding(false);
        if (Build.VERSION.SDK_INT >= 30) {
            getWindow().setDecorFitsSystemWindows(false);
            scroll.setOnApplyWindowInsetsListener((view, insets) -> {
                Insets edges = insets.getInsets(WindowInsets.Type.systemBars()
                        | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
                view.setPadding(edges.left, edges.top, edges.right, edges.bottom);
                return insets;
            });
        }

        LinearLayout form = column();
        form.setPadding(dp(20), dp(18), dp(20), dp(24));
        form.setFocusableInTouchMode(true);
        scroll.addView(form);

        TextView title = text(getString(R.string.app_name), 28, R.color.ink);
        title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        title.setAccessibilityHeading(true);
        place(form, title, 0);
        addStatusPanel(form);

        listenIp = field(form, R.string.listen_ip, R.id.bind_ip, settings.listenIp, IP_TEXT, false);
        LinearLayout ports = new LinearLayout(this);
        place(form, ports, 0);
        listenPort = field(weightedColumn(ports, true), R.string.listen_port,
                R.id.bind_port, settings.listenPort, NUMBER, false);
        targetPort = field(weightedColumn(ports, false), R.string.target_port,
                R.id.remote_port, settings.targetPort, NUMBER, false);
        addresses = field(form, R.string.address_pool, R.id.pool_input, settings.addresses,
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                        | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS,
                true);
        addresses.setHint(R.string.pool_hint);
        addresses.setMinLines(3);

        perAddress = toggle(form, R.id.weighting_input, R.string.per_address,
                R.string.weighting_help, settings.perAddress);

        LinearLayout timing = new LinearLayout(this);
        place(form, timing, 0);
        retries = field(weightedColumn(timing, true), R.string.retry_count,
                R.id.retry_input, settings.retries, NUMBER, false);
        timeout = field(weightedColumn(timing, false), R.string.connect_timeout,
                R.id.timeout_input, settings.timeout, NUMBER, false);
        race = toggle(form, R.id.race_input, R.string.parallel,
                R.string.parallel_help, settings.race);
        setContentView(scroll);
        form.requestFocus();
    }

    @Override
    protected void onStart() {
        super.onStart();
        RelayService.observe(observeStatus);
    }

    @Override
    protected void onStop() {
        RelayService.stopObserving(observeStatus);
        super.onStop();
    }

    private void addStatusPanel(LinearLayout form) {
        LinearLayout panel = column();
        panel.setPadding(dp(14), dp(12), dp(14), dp(12));
        GradientDrawable background = new GradientDrawable();
        background.setColor(getColor(R.color.panel));
        background.setCornerRadius(dp(12));
        panel.setBackground(background);
        place(form, panel, 12);

        currentStatus = text(getString(R.string.stopped), 16, R.color.ink);
        currentStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        place(panel, currentStatus, 0);
        counts = text("", 14, R.color.muted);
        counts.setVisibility(View.GONE);
        place(panel, counts, 4);

        action = new Button(this);
        action.setText(R.string.start);
        action.setAllCaps(false);
        action.setGravity(Gravity.CENTER);
        action.setMinHeight(dp(48));
        action.setOnClickListener(view -> {
            if (phase == RelayService.Phase.STOPPED) {
                startRelay();
            } else if (phase == RelayService.Phase.LISTENING) {
                startService(new Intent(this, RelayService.class).setAction(RelayService.STOP));
            }
        });
        place(form, action, 6);
    }

    private void startRelay() {
        for (View input : inputs) {
            if (input instanceof EditText) {
                ((EditText) input).setError(null);
            }
        }
        RelaySettings draft = new RelaySettings(value(listenIp), value(listenPort),
                value(targetPort), value(addresses), value(retries), value(timeout),
                perAddress.isChecked(), race.isChecked());
        try {
            draft.compile();
        } catch (RelaySettings.FieldException error) {
            reportField(error.field);
            return;
        } catch (AddressPool.ParseException error) {
            String message;
            switch (error.reason) {
                case EMPTY_POOL:
                    message = getString(R.string.empty_pool);
                    break;
                case NO_TARGETS:
                    message = getString(R.string.empty_pool_line, error.line);
                    break;
                default:
                    message = getString(R.string.bad_pool_line, error.line);
            }
            showInputError(addresses, message);
            return;
        }
        draft.save(this);
        getSystemService(InputMethodManager.class)
                .hideSoftInputFromWindow(action.getWindowToken(), 0);
        try {
            startForegroundService(new Intent(this, RelayService.class).setAction(RelayService.START));
            action.setEnabled(false);
            requestNotificationPermission();
        } catch (IllegalStateException | SecurityException error) {
            String detail = error.getLocalizedMessage();
            renderStatus(RelayService.Status.stopped(
                    detail == null ? getString(R.string.unknown_error) : detail));
        }
    }

    private void requestNotificationPermission() {
        if (Build.VERSION.SDK_INT < 33 || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                == PackageManager.PERMISSION_GRANTED) {
            return;
        }
        if (!getPreferences(MODE_PRIVATE).getBoolean("asked_for_notifications", false)) {
            getPreferences(MODE_PRIVATE).edit().putBoolean("asked_for_notifications", true).apply();
            requestPermissions(new String[] { Manifest.permission.POST_NOTIFICATIONS },
                    NOTICE_PERMISSION);
        }
    }

    private void reportField(RelaySettings.Field field) {
        switch (field) {
            case LISTEN_IP:
                showInputError(listenIp, getString(R.string.bad_listen_ip));
                break;
            case LISTEN_PORT:
                showInputError(listenPort, getString(R.string.bad_port));
                break;
            case TARGET_PORT:
                showInputError(targetPort, getString(R.string.bad_port));
                break;
            case RETRIES:
                showInputError(retries, getString(R.string.bad_retries));
                break;
            case TIMEOUT:
                showInputError(timeout, getString(R.string.bad_timeout,
                        RelaySettings.MAX_TIMEOUT_SECONDS));
                break;
        }
    }

    private void renderStatus(RelayService.Status status) {
        phase = status.phase;
        boolean stopped = phase == RelayService.Phase.STOPPED;
        boolean listening = phase == RelayService.Phase.LISTENING;
        for (View input : inputs) {
            input.setEnabled(stopped);
        }
        action.setEnabled(stopped || listening);
        action.setText(stopped ? R.string.start : R.string.stop);
        currentStatus.setTextColor(getColor(status.error == null ? R.color.ink : R.color.error));
        switch (phase) {
            case STOPPED:
                currentStatus.setText(status.error == null ? getString(R.string.stopped)
                        : getString(R.string.start_failed, status.error));
                break;
            case STARTING:
                currentStatus.setText(R.string.starting);
                break;
            case LISTENING:
                currentStatus.setText(getString(R.string.listening, status.address));
                break;
            case STOPPING:
                currentStatus.setText(R.string.stopping);
                break;
        }
        counts.setVisibility(listening ? View.VISIBLE : View.GONE);
        if (listening) {
            counts.setText(getString(R.string.sessions, status.active, status.failures));
        }
    }

    private EditText field(LinearLayout parent, int label, int id, String initial,
            int inputType, boolean multiline) {
        TextView caption = text(getString(label), 14, R.color.muted);
        caption.setLabelFor(id);
        place(parent, caption, 10);
        EditText input = new EditText(this);
        input.setId(id);
        input.setTextColor(getColor(R.color.ink));
        input.setSingleLine(!multiline);
        input.setInputType(inputType);
        input.setTypeface(Typeface.MONOSPACE);
        if (multiline) {
            input.setGravity(Gravity.TOP | Gravity.START);
        }
        input.setText(initial);
        place(parent, input, 0);
        inputs.add(input);
        return input;
    }

    private Switch toggle(LinearLayout parent, int id, int label, int hint, boolean checked) {
        Switch toggle = new Switch(this);
        toggle.setId(id);
        toggle.setText(label);
        toggle.setTextColor(getColor(R.color.ink));
        toggle.setChecked(checked);
        toggle.setMinHeight(dp(44));
        place(parent, toggle, 4);
        place(parent, text(getString(hint), 13, R.color.muted), 0);
        inputs.add(toggle);
        return toggle;
    }

    private LinearLayout column() {
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        return column;
    }

    private LinearLayout weightedColumn(LinearLayout row, boolean first) {
        LinearLayout column = column();
        LinearLayout.LayoutParams space = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1);
        if (first) {
            space.setMarginEnd(dp(12));
        }
        row.addView(column, space);
        return column;
    }

    private void place(LinearLayout parent, View child, int marginTop) {
        LinearLayout.LayoutParams layout = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        layout.topMargin = dp(marginTop);
        parent.addView(child, layout);
    }

    private TextView text(String value, int size, int color) {
        TextView text = new TextView(this);
        text.setText(value);
        text.setTextSize(size);
        text.setTextColor(getColor(color));
        return text;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private static void showInputError(EditText field, String message) {
        field.requestFocus();
        field.setError(message);
    }

    private static String value(EditText input) {
        return input.getText().toString();
    }
}
