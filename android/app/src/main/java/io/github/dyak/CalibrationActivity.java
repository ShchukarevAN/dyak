package io.github.dyak;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Color;
import android.os.Bundle;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.HashMap;

public final class CalibrationActivity extends Activity {
    static final String ACTION_RESULT = "io.github.dyak.CALIBRATION_RESULT";
    private static final String RECEIVER_PERMISSION = "io.github.dyak.permission.CALIBRATION_RESULT";
    static final String EXTRA_TEXT = "recognized_text";
    static final String EXTRA_ERROR = "recognition_error";
    private static final int MIN_SAMPLES = 12;
    private static final int MAX_SAMPLES = 40;

    private final List<String> phrases = new ArrayList<>();
    private final List<Observation> observations = new ArrayList<>();
    private TextView phraseView;
    private TextView progressView;
    private TextView confidenceView;
    private TextView statusView;
    private ProgressBar progressBar;
    private int position;
    private boolean finished;
    private boolean receiverRegistered;

    private final BroadcastReceiver resultReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String error = intent.getStringExtra(EXTRA_ERROR);
            if (error != null && !error.isEmpty()) {
                statusView.setText("Запись не принята: " + error + " Повторите эту фразу.");
                return;
            }
            String recognized = intent.getStringExtra(EXTRA_TEXT);
            if (recognized == null || recognized.trim().isEmpty()) {
                statusView.setText("Речь не распознана. Повторите эту фразу.");
                return;
            }
            acceptResult(recognized);
        }
    };

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        setTitle("Дьяк — калибровка голоса");
        loadPhrases();
        if (phrases.isEmpty()) {
            finish();
            return;
        }
        Collections.shuffle(phrases);
        getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE)
                .edit().putBoolean("calibration_active", true).apply();

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        int margin = dp(24);
        content.setPadding(margin, margin, margin, margin);

        TextView intro = text("Произносите фразы естественно. Нажмите выбранную системную кнопку, скажите фразу и нажмите кнопку ещё раз.", 16);
        content.addView(intro);
        phraseView = text("", 22);
        phraseView.setPadding(0, dp(24), 0, dp(20));
        content.addView(phraseView);
        progressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setMax(MAX_SAMPLES);
        content.addView(progressBar);
        progressView = text("", 14);
        progressView.setPadding(0, dp(8), 0, dp(4));
        content.addView(progressView);
        confidenceView = text("Уверенность профиля: 0%", 15);
        content.addView(confidenceView);
        statusView = text("Нажмите системную кнопку, произнесите фразу и нажмите её ещё раз.", 15);
        statusView.setPadding(0, dp(12), 0, dp(20));
        content.addView(statusView);
        Button cancel = new Button(this);
        cancel.setText("Остановить калибровку");
        cancel.setOnClickListener(view -> finish());
        content.addView(cancel);
        setContentView(content);
        showCurrentPhrase();
    }

    @Override
    protected void onStart() {
        super.onStart();
        IntentFilter filter = new IntentFilter(ACTION_RESULT);
        registerCalibrationReceiver(filter);
        receiverRegistered = true;
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    private void registerCalibrationReceiver(IntentFilter filter) {
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            registerReceiver(resultReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            // Before API 33, a signature permission prevents other apps from spoofing this broadcast.
            registerReceiver(resultReceiver, filter, RECEIVER_PERMISSION, null);
        }
    }

    @Override
    protected void onStop() {
        if (receiverRegistered) {
            unregisterReceiver(resultReceiver);
            receiverRegistered = false;
        }
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        if (!finished) {
            getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE)
                    .edit().putBoolean("calibration_active", false).apply();
        }
        super.onDestroy();
    }

    private void loadPhrases() {
        try (java.io.BufferedReader reader = new java.io.BufferedReader(
                new java.io.InputStreamReader(getAssets().open("calibration-phrases.txt"), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (!line.trim().isEmpty()) phrases.add(line.trim());
            }
        } catch (Exception error) {
            android.widget.Toast.makeText(this, "Не удалось загрузить фразы калибровки", android.widget.Toast.LENGTH_LONG).show();
        }
    }

    private void acceptResult(String recognized) {
        String expected = phrases.get(position);
        double score = similarity(expected, recognized);
        observations.add(new Observation(expected, recognized, score));
        int completed = observations.size();
        double confidence = confidence();
        progressBar.setProgress(completed);
        progressView.setText("Пройдено фраз: " + completed + " из " + MAX_SAMPLES);
        confidenceView.setText(String.format(Locale.ROOT, "Уверенность профиля: %.0f%%", confidence * 100));
        statusView.setText(String.format(Locale.ROOT,
                "Распознано: %s\nСовпадение с фразой: %.0f%%.", recognized, score * 100));

        long goodRecent = observations.subList(Math.max(0, completed - 8), completed)
                .stream().filter(item -> item.score >= 0.70).count();
        if ((completed >= MIN_SAMPLES && confidence >= 0.82 && goodRecent >= 6)
                || completed >= MAX_SAMPLES) {
            finishCalibration(confidence);
            return;
        }
        position++;
        showCurrentPhrase();
    }

    private void showCurrentPhrase() {
        phraseView.setText(phrases.get(position));
        progressBar.setProgress(observations.size());
        progressView.setText("Пройдено фраз: " + observations.size() + " из " + MAX_SAMPLES);
        confidenceView.setText(String.format(Locale.ROOT, "Уверенность профиля: %.0f%%", confidence() * 100));
        statusView.setText("Нажмите системную кнопку, произнесите фразу и нажмите её ещё раз.");
    }

    private double confidence() {
        if (observations.isEmpty()) return 0;
        int start = Math.max(0, observations.size() - 8);
        double total = 0;
        for (int index = start; index < observations.size(); index++) total += observations.get(index).score;
        return total / (observations.size() - start);
    }

    private static double similarity(String expected, String recognized) {
        String[] left = TextInsertion.normalize(expected).split(" ");
        String[] right = TextInsertion.normalize(recognized).split(" ");
        if (left.length == 1 && left[0].isEmpty()) return 0;
        int[][] lcs = new int[left.length + 1][right.length + 1];
        for (int i = 1; i <= left.length; i++) {
            for (int j = 1; j <= right.length; j++) {
                lcs[i][j] = left[i - 1].equals(right[j - 1])
                        ? lcs[i - 1][j - 1] + 1
                        : Math.max(lcs[i - 1][j], lcs[i][j - 1]);
            }
        }
        return (2.0 * lcs[left.length][right.length]) / (left.length + right.length);
    }

    private void finishCalibration(double confidence) {
        try {
            JSONObject profile = buildProfile(confidence);
            File directory = new File(getFilesDir(), "calibration");
            if (!directory.isDirectory() && !directory.mkdirs()) {
                throw new java.io.IOException("не удалось создать папку профиля");
            }
            File destination = new File(directory, "profile.json");
            File temporary = new File(directory, "profile.json.tmp");
            try (OutputStreamWriter writer = new OutputStreamWriter(
                    new FileOutputStream(temporary), StandardCharsets.UTF_8)) {
                writer.write(profile.toString(2));
            }
            android.system.Os.rename(temporary.getAbsolutePath(), destination.getAbsolutePath());
            finished = true;
            getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE)
                    .edit().putBoolean("calibration_active", false).apply();
            phraseView.setText("Калибровка завершена");
            confidenceView.setText(String.format(Locale.ROOT, "Уверенность профиля: %.0f%%", confidence * 100));
            progressView.setText("Пройдено фраз: " + observations.size() + " из " + MAX_SAMPLES);
            statusView.setText("Профиль сохранён локально и будет применяться к следующим распознаваниям.");
        } catch (Exception error) {
            statusView.setText("Не удалось сохранить профиль: " + error.getMessage());
        }
    }

    private JSONObject buildProfile(double confidence) throws Exception {
        JSONObject phraseCorrections = new JSONObject();
        Map<String, WordCorrection> words = new HashMap<>();
        JSONArray items = new JSONArray();
        for (Observation observation : observations) {
            JSONObject item = new JSONObject();
            item.put("expected", observation.expected);
            item.put("recognized", observation.recognized);
            item.put("score", observation.score);
            items.put(item);

            String expected = TextInsertion.normalize(observation.expected);
            String recognized = TextInsertion.normalize(observation.recognized);
            if (recognized.isEmpty() || recognized.equals(expected) || observation.score < 0.55) continue;
            JSONObject phrase = phraseCorrections.optJSONObject(recognized);
            if (phrase == null) phrase = new JSONObject();
            phrase.put("to", observation.expected);
            phrase.put("count", phrase.optInt("count") + 1);
            phraseCorrections.put(recognized, phrase);

            String[] oldWords = recognized.split(" ");
            String[] newWords = expected.split(" ");
            if (oldWords.length == newWords.length) {
                for (int i = 0; i < oldWords.length; i++) {
                    if (oldWords[i].equals(newWords[i])) continue;
                    WordCorrection correction = words.get(oldWords[i]);
                    if (correction == null) {
                        correction = new WordCorrection(newWords[i]);
                        words.put(oldWords[i], correction);
                    } else {
                        correction.count++;
                    }
                    correction.to = newWords[i];
                }
            }
        }
        JSONObject wordCorrections = new JSONObject();
        for (Map.Entry<String, WordCorrection> entry : words.entrySet()) {
            JSONObject correction = new JSONObject();
            correction.put("to", entry.getValue().to);
            correction.put("count", entry.getValue().count);
            wordCorrections.put(entry.getKey(), correction);
        }
        JSONObject profile = new JSONObject();
        profile.put("version", 1);
        profile.put("method", "calibration-correction-v1");
        profile.put("samples", observations.size());
        profile.put("confidence", confidence);
        profile.put("observations", items);
        profile.put("phrase_corrections", phraseCorrections);
        profile.put("word_corrections", wordCorrections);
        return profile;
    }

    private TextView text(String value, int size) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(Color.DKGRAY);
        return view;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private static final class Observation {
        final String expected;
        final String recognized;
        final double score;

        Observation(String expected, String recognized, double score) {
            this.expected = expected;
            this.recognized = recognized;
            this.score = score;
        }
    }

    private static final class WordCorrection {
        String to;
        int count;

        WordCorrection(String to) {
            this.to = to;
            count = 1;
        }
    }
}
