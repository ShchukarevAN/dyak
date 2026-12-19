package io.github.dyak;

import android.annotation.SuppressLint;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;

import java.util.Arrays;

final class AudioCapture {
    private static final int SAMPLE_RATE = 16_000;
    private static final int MAX_SAMPLES = SAMPLE_RATE * 60;

    private final AudioRecord recorder;
    private final FloatSamples samples = new FloatSamples();
    private final Thread thread;
    private volatile boolean running = true;
    private volatile String error;
    private final LevelListener levelListener;

    interface LevelListener {
        void onLevel(float level);
    }

    @SuppressLint("MissingPermission")
    static AudioCapture start(LevelListener levelListener) {
        int minimum = AudioRecord.getMinBufferSize(
                SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        if (minimum <= 0) throw new IllegalStateException("микрофон не поддерживает 16 кГц mono");
        AudioRecord recorder = new AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                Math.max(minimum * 2, SAMPLE_RATE));
        if (recorder.getState() != AudioRecord.STATE_INITIALIZED) {
            recorder.release();
            throw new IllegalStateException("не удалось открыть микрофон");
        }
        return new AudioCapture(recorder, levelListener);
    }

    private AudioCapture(AudioRecord recorder, LevelListener levelListener) {
        this.recorder = recorder;
        this.levelListener = levelListener;
        recorder.startRecording();
        thread = new Thread(this::capture, "dyak-audio-capture");
        thread.start();
    }

    float[] stop() throws InterruptedException {
        running = false;
        try {
            recorder.stop();
        } catch (IllegalStateException ignored) {
        }
        thread.join(2_000);
        if (thread.isAlive()) throw new IllegalStateException("микрофон не остановился");
        if (error != null) throw new IllegalStateException(error);
        float[] result = samples.toArray();
        if (result.length < 320) throw new IllegalStateException("запись слишком короткая");
        return result;
    }

    private void capture() {
        short[] buffer = new short[2_048];
        try {
            while (running && samples.size() < MAX_SAMPLES) {
                int count = recorder.read(buffer, 0, buffer.length, AudioRecord.READ_BLOCKING);
                if (count < 0) {
                    if (running) error = "ошибка чтения микрофона: " + count;
                    break;
                }
                double sumSquares = 0.0;
                int peak = 0;
                for (int i = 0; i < count && samples.size() < MAX_SAMPLES; i++) {
                    short value = buffer[i];
                    float normalized = value / 32768.0f;
                    samples.add(normalized);
                    sumSquares += normalized * normalized;
                    peak = Math.max(peak, Math.abs((int) value));
                }
                if (levelListener != null && count > 0) {
                    float rms = (float) Math.sqrt(sumSquares / count);
                    float level = Math.min(1.0f, Math.max(rms * 8.0f, peak / 32768.0f * 0.35f));
                    levelListener.onLevel(level);
                }
            }
        } finally {
            try {
                recorder.stop();
            } catch (IllegalStateException ignored) {
            }
            recorder.release();
        }
    }

    private static final class FloatSamples {
        private float[] values = new float[32_768];
        private int size;

        synchronized void add(float value) {
            if (size == values.length) values = Arrays.copyOf(values, values.length * 2);
            values[size++] = value;
        }

        synchronized int size() {
            return size;
        }

        synchronized float[] toArray() {
            return Arrays.copyOf(values, size);
        }
    }
}
