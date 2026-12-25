package io.github.dyak;

import android.Manifest;
import android.app.Activity;
import android.content.ComponentName;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.os.Bundle;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

public final class MainActivity extends Activity {
    public static final String PREFS = "dyak_settings";
    public static final String PREF_NOTIFICATIONS = "notifications";
    public static final String EXTRA_REQUEST_MICROPHONE = "request_microphone";
    private static final int AUDIO_PERMISSION_REQUEST = 10;
    private static final int NOTIFICATION_PERMISSION_REQUEST = 11;

    private CheckBox accessibility;
    private CheckBox notifications;
    private TextView status;
    private Button modelButton;
    private Button microphoneButton;
    private Button notificationButton;
    private boolean refreshing;
    private boolean openAccessibilityAfterPermission;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        setTitle("Дьяк");

        ScrollView scroll = new ScrollView(this);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        int margin = dp(24);
        content.setPadding(margin, margin, margin, margin);
        scroll.addView(content);

        TextView title = text("Дьяк", 30, Color.rgb(25, 30, 45));
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        content.addView(title);
        TextView version = text("Версия: " + BuildConfig.VERSION_NAME, 14, Color.GRAY);
        version.setPadding(0, dp(2), 0, dp(8));
        content.addView(version);
        TextView description = text(
                "Диктовка в любом приложении через системную кнопку "
                        + "специальных возможностей. Текст вставляется в поле и копируется в буфер.",
                17,
                Color.DKGRAY);
        description.setPadding(0, dp(8), 0, dp(22));
        content.addView(description);

        accessibility = checkBox("Включить кнопку диктовки");
        notifications = checkBox("Показывать всплывающие уведомления");
        content.addView(accessibility);
        content.addView(notifications);

        microphoneButton = new Button(this);
        microphoneButton.setText("Разрешить микрофон");
        microphoneButton.setOnClickListener(view -> requestMicrophoneIfNeeded());
        content.addView(microphoneButton);

        notificationButton = new Button(this);
        notificationButton.setText("Разрешить уведомления");
        notificationButton.setOnClickListener(view -> requestNotificationsIfNeeded());
        content.addView(notificationButton);

        status = text("", 15, Color.DKGRAY);
        status.setPadding(0, dp(18), 0, dp(18));
        content.addView(status);

        modelButton = new Button(this);
        modelButton.setText(R.string.download_model);
        modelButton.setOnClickListener(view -> downloadModel());
        content.addView(modelButton);

        Button calibrationButton = new Button(this);
        calibrationButton.setText("Калибровать голос…");
        calibrationButton.setOnClickListener(view ->
                startActivity(new Intent(this, CalibrationActivity.class)));
        content.addView(calibrationButton);

        Button openSettings = new Button(this);
        openSettings.setText("Открыть специальные возможности");
        openSettings.setOnClickListener(view -> openAccessibilitySettings());
        content.addView(openSettings);

        TextView help = text(
                "Как пользоваться:\n1. Дайте Дьяку доступ к микрофону.\n"
                        + "2. Включите службу и назначьте ей системную кнопку.\n"
                        + "3. Поставьте курсор в текстовое поле любого приложения.\n"
                        + "4. Нажмите кнопку, говорите, а затем нажмите плавающий значок микрофона "
                        + "внизу или системную кнопку ещё раз.",
                15,
                Color.DKGRAY);
        help.setPadding(0, dp(24), 0, 0);
        content.addView(help);
        setContentView(scroll);

        SharedPreferences preferences = getSharedPreferences(PREFS, MODE_PRIVATE);
        notifications.setChecked(preferences.getBoolean(PREF_NOTIFICATIONS, true));
        notifications.setOnCheckedChangeListener((button, enabled) ->
                preferences.edit().putBoolean(PREF_NOTIFICATIONS, enabled).apply());
        accessibility.setOnCheckedChangeListener((button, enabled) -> {
            if (refreshing) return;
            if (enabled) {
                openAccessibilityAfterPermission = true;
                continueAccessibilitySetup();
            } else if (!DyakAccessibilityService.disableIfRunning()) {
                openAccessibilitySettings();
            }
        });

        handleIntent(getIntent());
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshStatus();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode == AUDIO_PERMISSION_REQUEST &&
                (results.length == 0 || results[0] != PackageManager.PERMISSION_GRANTED)) {
            Toast.makeText(this, "Без микрофона диктовка не работает", Toast.LENGTH_LONG).show();
        }
        if (requestCode == AUDIO_PERMISSION_REQUEST &&
                results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) {
            continueAccessibilitySetup();
        } else if (requestCode == NOTIFICATION_PERMISSION_REQUEST
                && openAccessibilityAfterPermission) {
            openAccessibilityAfterPermission = false;
            openAccessibilitySettings();
        }
        refreshStatus();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIntent(intent);
    }

    private void handleIntent(Intent intent) {
        if (intent != null && intent.getBooleanExtra(EXTRA_REQUEST_MICROPHONE, false)) {
            requestMicrophoneIfNeeded();
        }
    }

    private boolean requestMicrophoneIfNeeded() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, AUDIO_PERMISSION_REQUEST);
            return false;
        }
        return true;
    }

    private boolean requestNotificationsIfNeeded() {
        if (android.os.Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(
                    new String[]{Manifest.permission.POST_NOTIFICATIONS},
                    NOTIFICATION_PERMISSION_REQUEST);
            return false;
        }
        return true;
    }

    private void continueAccessibilitySetup() {
        if (!requestMicrophoneIfNeeded()) return;
        if (!requestNotificationsIfNeeded()) return;
        openAccessibilityAfterPermission = false;
        openAccessibilitySettings();
    }

    private void downloadModel() {
        modelButton.setEnabled(false);
        new Thread(() -> {
            try {
                ModelManager.ensureDownloaded(this, (percent, downloaded, total) ->
                        runOnUiThread(() -> status.setText(String.format(
                                java.util.Locale.US,
                                "Загрузка GigaAM: %d%% — %.1f / %.1f MiB",
                                percent,
                                downloaded / 1048576.0,
                                total / 1048576.0))));
                runOnUiThread(() -> {
                    Toast.makeText(this, "Модель GigaAM готова", Toast.LENGTH_LONG).show();
                    refreshStatus();
                });
            } catch (Exception error) {
                runOnUiThread(() -> {
                    modelButton.setEnabled(true);
                    status.setText(getString(R.string.download_error, error.getMessage()));
                });
            }
        }, "dyak-model-download").start();
    }

    private void openAccessibilitySettings() {
        startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
    }

    private void refreshStatus() {
        boolean enabled = isAccessibilityServiceEnabled();
        boolean microphone = checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED;
        refreshing = true;
        accessibility.setChecked(enabled);
        refreshing = false;
        microphoneButton.setEnabled(!microphone);
        microphoneButton.setText(microphone ? "Микрофон разрешён" : "Разрешить микрофон");
        boolean notificationPermission = android.os.Build.VERSION.SDK_INT < 33
                || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                == PackageManager.PERMISSION_GRANTED;
        notificationButton.setEnabled(!notificationPermission);
        notificationButton.setText(notificationPermission
                ? "Уведомления разрешены" : "Разрешить уведомления");
        boolean modelReady = ModelManager.isComplete(this);
        modelButton.setEnabled(!modelReady);
        modelButton.setText(modelReady ? R.string.model_installed : R.string.download_model);
        status.setText(getString(
                R.string.status_format,
                getString(enabled ? R.string.service_enabled : R.string.service_disabled),
                getString(microphone ? R.string.microphone_allowed : R.string.microphone_denied),
                getString(modelReady ? R.string.model_ready : R.string.model_required)));
    }

    private boolean isAccessibilityServiceEnabled() {
        ComponentName component = new ComponentName(this, DyakAccessibilityService.class);
        String expected = component.flattenToString();
        String enabled = Settings.Secure.getString(
                getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        if (enabled == null) return false;
        TextUtils.SimpleStringSplitter splitter = new TextUtils.SimpleStringSplitter(':');
        splitter.setString(enabled);
        for (String name : splitter) {
            if (expected.equalsIgnoreCase(name)) return true;
        }
        return false;
    }

    private CheckBox checkBox(String label) {
        CheckBox box = new CheckBox(this);
        box.setText(label);
        box.setTextSize(17);
        box.setMinHeight(dp(52));
        return box;
    }

    private TextView text(String value, int size, int color) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(color);
        return view;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
