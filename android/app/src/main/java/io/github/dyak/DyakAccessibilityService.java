package io.github.dyak;

import android.Manifest;
import android.accessibilityservice.AccessibilityButtonController;
import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.media.AudioManager;
import android.media.ToneGenerator;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.graphics.PixelFormat;
import android.view.Gravity;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.Toast;

import java.lang.ref.WeakReference;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class DyakAccessibilityService extends AccessibilityService {
    private static final int IDLE = 0;
    private static final int RECORDING = 1;
    private static final int PROCESSING = 2;
    private static final int DOWNLOADING = 3;
    private static final String CHANNEL = "dyak_progress";
    private static final int PROGRESS_NOTIFICATION = 37;
    private static WeakReference<DyakAccessibilityService> current = new WeakReference<>(null);

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final AccessibilityButtonController.AccessibilityButtonCallback buttonCallback =
            new AccessibilityButtonController.AccessibilityButtonCallback() {
                @Override
                public void onClicked(AccessibilityButtonController controller) {
                    toggleDictation();
                }

                @Override
                public void onAvailabilityChanged(
                        AccessibilityButtonController controller, boolean available) {
                    if (!available) notifyUser("Назначьте Дьяку кнопку специальных возможностей");
                }
            };

    private AudioCapture capture;
    private GigaAmTranscriber transcriber;
    private AccessibilityNodeInfo target;
    private CharSequence targetText;
    private int targetSelectionStart = -1;
    private int targetSelectionEnd = -1;
    private WindowManager windowManager;
    private RecordingOverlayView recordingOverlay;
    private int state = IDLE;
    private boolean calibrationRecording;

    public static boolean disableIfRunning() {
        DyakAccessibilityService service = current.get();
        if (service == null) return false;
        service.disableSelf();
        return true;
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        current = new WeakReference<>(this);
        AccessibilityServiceInfo info = getServiceInfo();
        info.flags |= AccessibilityServiceInfo.FLAG_REQUEST_ACCESSIBILITY_BUTTON
                | AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS;
        setServiceInfo(info);
        getAccessibilityButtonController().registerAccessibilityButtonCallback(buttonCallback);
        createNotificationChannel();
        notifyUser("Дьяк готов к диктовке");
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (state != IDLE || event == null) return;
        AccessibilityNodeInfo source = event.getSource();
        if (source != null && source.isEditable()
                && (source.isFocused()
                || event.getEventType() == AccessibilityEvent.TYPE_VIEW_FOCUSED
                || event.getEventType() == AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED)) {
            rememberTarget(source);
        }
    }

    @Override
    public void onInterrupt() {
        cancelRecording();
    }

    @Override
    public void onDestroy() {
        getAccessibilityButtonController().unregisterAccessibilityButtonCallback(buttonCallback);
        cancelRecording();
        removeRecordingOverlay();
        worker.shutdownNow();
        if (transcriber != null) {
            transcriber.close();
            transcriber = null;
        }
        releaseTarget();
        current.clear();
        super.onDestroy();
    }

    private void toggleDictation() {
        if (state == RECORDING) {
            stopAndTranscribe();
        } else if (state == IDLE) {
            if (!ModelManager.isComplete(this)) downloadModel();
            else startRecording();
        } else {
            notifyUser(state == DOWNLOADING
                    ? "Модель GigaAM ещё загружается"
                    : "GigaAM ещё распознаёт предыдущую запись");
        }
    }

    private void startRecording() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            notifyUser("Откройте Дьяк и разрешите доступ к микрофону");
            Intent open = new Intent(this, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    .putExtra(MainActivity.EXTRA_REQUEST_MICROPHONE, true);
            startActivity(open);
            return;
        }
        calibrationRecording = getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE)
                .getBoolean("calibration_active", false);
        if (!calibrationRecording) rememberCurrentInput();
        try {
            capture = AudioCapture.start(level -> main.post(() -> {
                if (state == RECORDING && recordingOverlay != null) {
                    recordingOverlay.setLevel(level);
                }
            }));
            state = RECORDING;
            showRecordingOverlay();
            beep(ToneGenerator.TONE_PROP_BEEP);
            notifyUser("Запись… нажмите значок микрофона или кнопку ещё раз для остановки");
        } catch (RuntimeException error) {
            capture = null;
            state = IDLE;
            notifyUser("Не удалось начать запись: " + error.getMessage());
        }
    }

    private void stopAndTranscribe() {
        AudioCapture active = capture;
        capture = null;
        boolean calibration = calibrationRecording;
        calibrationRecording = false;
        state = PROCESSING;
        removeRecordingOverlay();
        beep(ToneGenerator.TONE_PROP_ACK);
        notifyUser("Распознавание GigaAM…");
        worker.execute(() -> {
            try {
                float[] samples = active.stop();
                if (transcriber == null) transcriber = new GigaAmTranscriber(this);
                String recognized = transcriber.transcribe(samples);
                if (recognized.trim().isEmpty()) throw new IllegalStateException("речь не распознана");
                if (calibration) {
                    sendCalibrationResult(recognized, null);
                    main.post(() -> {
                        state = IDLE;
                        releaseTarget();
                    });
                    return;
                }
                String personalized = TextInsertion.personalize(this, recognized);
                main.post(() -> {
                    insertAndCopy(personalized);
                    state = IDLE;
                    releaseTarget();
                    beep(ToneGenerator.TONE_PROP_ACK);
                });
            } catch (Exception error) {
                if (calibration) {
                    sendCalibrationResult(null, error.getMessage());
                    main.post(() -> {
                        state = IDLE;
                        releaseTarget();
                    });
                    return;
                }
                main.post(() -> {
                    state = IDLE;
                    releaseTarget();
                    beep(ToneGenerator.TONE_PROP_NACK);
                    notifyUser("Ошибка GigaAM: " + error.getMessage());
                });
            }
        });
    }

    private void sendCalibrationResult(String text, String error) {
        Intent result = new Intent(CalibrationActivity.ACTION_RESULT).setPackage(getPackageName());
        if (text != null) result.putExtra(CalibrationActivity.EXTRA_TEXT, text);
        if (error != null) result.putExtra(CalibrationActivity.EXTRA_ERROR, error);
        sendBroadcast(result);
    }

    private void downloadModel() {
        state = DOWNLOADING;
        notifyUser("Началась загрузка GigaAM — около 851 MiB");
        worker.execute(() -> {
            try {
                ModelManager.ensureDownloaded(this, this::showDownloadProgress);
                cancelProgressNotification();
                main.post(() -> {
                    state = IDLE;
                    notifyUser("Модель GigaAM загружена. Нажмите кнопку ещё раз для записи");
                });
            } catch (Exception error) {
                cancelProgressNotification();
                main.post(() -> {
                    state = IDLE;
                    notifyUser("Ошибка загрузки GigaAM: " + error.getMessage());
                });
            }
        });
    }

    private void rememberCurrentInput() {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return;
        AccessibilityNodeInfo focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        if (focused != null && focused.isEditable()) rememberTarget(focused);
    }

    private void rememberTarget(AccessibilityNodeInfo node) {
        releaseTarget();
        target = AccessibilityNodeInfo.obtain(node);
        targetText = node.getText();
        targetSelectionStart = node.getTextSelectionStart();
        targetSelectionEnd = node.getTextSelectionEnd();
    }

    private void releaseTarget() {
        if (target != null) {
            target.recycle();
            target = null;
        }
        targetText = null;
        targetSelectionStart = -1;
        targetSelectionEnd = -1;
    }

    private void insertAndCopy(String recognized) {
        String text = TextInsertion.postprocess(recognized);
        ClipboardManager clipboard = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        clipboard.setPrimaryClip(ClipData.newPlainText("Дьяк", text));
        AccessibilityNodeInfo input = target;
        if (input == null) {
            rememberCurrentInput();
            input = target;
        } else {
            input.refresh();
        }
        if (input == null || !input.isEditable()) {
            notifyUser("Текст скопирован; текстовое поле не найдено");
            return;
        }
        CharSequence currentText = input.getText();
        String existing = currentText == null
                ? (targetText == null ? "" : targetText.toString())
                : currentText.toString();
        int selectionStart = input.getTextSelectionStart();
        int selectionEnd = input.getTextSelectionEnd();
        if (selectionStart < 0) selectionStart = targetSelectionStart;
        if (selectionEnd < 0) selectionEnd = targetSelectionEnd;
        TextInsertion.MergeResult merged = TextInsertion.merge(
                existing, selectionStart, selectionEnd, text);
        Bundle setText = new Bundle();
        setText.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, merged.text);
        boolean inserted = input.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, setText);
        if (inserted) {
            Bundle selection = new Bundle();
            selection.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, merged.cursor);
            selection.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, merged.cursor);
            input.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selection);
        } else {
            input.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
            inserted = input.performAction(AccessibilityNodeInfo.ACTION_PASTE);
        }
        notifyUser(inserted
                ? "Текст вставлен и скопирован"
                : "Вставка недоступна; текст скопирован");
    }

    private void cancelRecording() {
        AudioCapture active = capture;
        capture = null;
        removeRecordingOverlay();
        if (active != null) worker.execute(() -> {
            try {
                active.stop();
            } catch (Exception ignored) {
            }
        });
        state = IDLE;
    }

    private void showRecordingOverlay() {
        if (recordingOverlay != null) return;
        windowManager = (WindowManager) getSystemService(WINDOW_SERVICE);
        recordingOverlay = new RecordingOverlayView(this, view -> stopAndTranscribe());
        int size = Math.round(72 * getResources().getDisplayMetrics().density);
        WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                size,
                size,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        params.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        params.y = Math.round(88 * getResources().getDisplayMetrics().density);
        try {
            windowManager.addView(recordingOverlay, params);
        } catch (RuntimeException error) {
            recordingOverlay = null;
            notifyUser("Не удалось показать индикатор записи");
        }
    }

    private void removeRecordingOverlay() {
        if (recordingOverlay == null || windowManager == null) return;
        try {
            windowManager.removeView(recordingOverlay);
        } catch (IllegalArgumentException ignored) {
        }
        recordingOverlay = null;
    }

    private void notifyUser(String message) {
        SharedPreferences preferences = getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE);
        if (preferences.getBoolean(MainActivity.PREF_NOTIFICATIONS, true)) {
            Toast.makeText(this, message, Toast.LENGTH_LONG).show();
        }
    }

    private void showDownloadProgress(int percent, long downloaded, long total) {
        SharedPreferences preferences = getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE);
        if (!preferences.getBoolean(MainActivity.PREF_NOTIFICATIONS, true)) return;
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent pending = PendingIntent.getActivity(
                this, 0, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        String progress = String.format(Locale.US, "%d%% — %.1f / %.1f MiB",
                percent, downloaded / 1048576.0, total / 1048576.0);
        Notification notification = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_dyak_status)
                .setContentTitle("Загрузка GigaAM")
                .setContentText(progress)
                .setProgress(100, percent, false)
                .setOnlyAlertOnce(true)
                .setOngoing(true)
                .setContentIntent(pending)
                .build();
        getSystemService(NotificationManager.class).notify(PROGRESS_NOTIFICATION, notification);
    }

    private void createNotificationChannel() {
        NotificationChannel channel = new NotificationChannel(
                CHANNEL, "GigaAM", NotificationManager.IMPORTANCE_LOW);
        channel.setDescription("Загрузка и обработка локальной модели");
        getSystemService(NotificationManager.class).createNotificationChannel(channel);
    }

    private void cancelProgressNotification() {
        getSystemService(NotificationManager.class).cancel(PROGRESS_NOTIFICATION);
    }

    private void beep(int tone) {
        ToneGenerator generator = new ToneGenerator(AudioManager.STREAM_NOTIFICATION, 70);
        generator.startTone(tone, 120);
        main.postDelayed(generator::release, 200);
    }
}
