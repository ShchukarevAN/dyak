package io.github.dyak;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OnnxValue;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;
import ai.onnxruntime.TensorInfo;

import org.jtransforms.fft.FloatFFT_1D;

import android.content.Context;

import java.io.Closeable;
import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

final class GigaAmTranscriber implements Closeable {
    private static final int SAMPLE_RATE = 16_000;
    private static final int N_FFT = 320;
    private static final int WIN_LENGTH = 320;
    private static final int HOP_LENGTH = 160;
    private static final int N_MELS = 64;
    private static final int ENCODER_WIDTH = 768;
    private static final int PREDICTOR_WIDTH = 320;
    private static final int MAX_SYMBOLS_PER_FRAME = 3;
    private static final int CHUNK_SAMPLES = SAMPLE_RATE * 22;

    private final OrtEnvironment environment;
    private final OrtSession encoder;
    private final OrtSession decoder;
    private final OrtSession joint;
    private final SentencePieceDecoder tokenizer;

    GigaAmTranscriber(Context context) throws Exception {
        File directory = ModelManager.directory(context);
        environment = OrtEnvironment.getEnvironment();
        OrtSession.SessionOptions options = new OrtSession.SessionOptions();
        options.setIntraOpNumThreads(Math.max(1,
                Math.min(4, Runtime.getRuntime().availableProcessors())));
        encoder = environment.createSession(
                new File(directory, "v3_e2e_rnnt_encoder.onnx").getAbsolutePath(), options);
        decoder = environment.createSession(
                new File(directory, "v3_e2e_rnnt_decoder.onnx").getAbsolutePath(), options);
        joint = environment.createSession(
                new File(directory, "v3_e2e_rnnt_joint.onnx").getAbsolutePath(), options);
        options.close();
        tokenizer = new SentencePieceDecoder(new File(directory, "tokenizer.model"));
    }

    String transcribe(float[] samples) throws Exception {
        if (samples.length > SAMPLE_RATE * 25) {
            StringBuilder result = new StringBuilder();
            for (int offset = 0; offset < samples.length; offset += CHUNK_SAMPLES) {
                int length = Math.min(CHUNK_SAMPLES, samples.length - offset);
                if (length < WIN_LENGTH) continue;
                float[] chunk = new float[length];
                System.arraycopy(samples, offset, chunk, 0, length);
                String text = transcribeShort(chunk).trim();
                if (!text.isEmpty()) {
                    if (result.length() > 0) result.append(' ');
                    result.append(text);
                }
            }
            return result.toString();
        }
        return transcribeShort(samples);
    }

    private String transcribeShort(float[] samples) throws Exception {
        Features features = logMel(samples);
        try (OnnxTensor audio = floatTensor(features.values,
                     new long[]{1, N_MELS, features.frames});
             OnnxTensor length = longTensor(new long[]{features.frames}, new long[]{1})) {
            Map<String, OnnxTensor> inputs = new HashMap<>();
            inputs.put("audio_signal", audio);
            inputs.put("length", length);
            try (OrtSession.Result outputs = encoder.run(inputs)) {
                OnnxTensor encodedTensor = output(outputs, "encoded");
                TensorInfo info = (TensorInfo) encodedTensor.getInfo();
                long[] shape = info.getShape();
                if (shape.length != 3 || shape[1] != ENCODER_WIDTH) {
                    throw new IllegalStateException("неверная форма encoded");
                }
                int encodedFrames = Math.toIntExact(shape[2]);
                float[] encoded = toArray(encodedTensor.getFloatBuffer());
                IntBuffer lengths = output(outputs, "encoded_len").getIntBuffer();
                int activeFrames = lengths == null || !lengths.hasRemaining() ? 0 : lengths.get();
                return decodeRnnt(encoded, encodedFrames, Math.max(0, activeFrames));
            }
        }
    }

    private String decodeRnnt(float[] encoded, int encodedFrames, int activeFrames) throws Exception {
        int blank = tokenizer.size();
        List<Integer> tokens = new ArrayList<>();
        long lastLabel = blank;
        float[] hidden = new float[PREDICTOR_WIDTH];
        float[] cell = new float[PREDICTOR_WIDTH];
        boolean hasState = false;

        for (int frame = 0; frame < Math.min(encodedFrames, activeFrames); frame++) {
            for (int symbol = 0; symbol < MAX_SYMBOLS_PER_FRAME; symbol++) {
                long label = hasState ? lastLabel : blank;
                float[] prediction;
                float[] nextHidden;
                float[] nextCell;
                try (OnnxTensor x = longTensor(new long[]{label}, new long[]{1, 1});
                     OnnxTensor h = floatTensor(hidden, new long[]{1, 1, PREDICTOR_WIDTH});
                     OnnxTensor c = floatTensor(cell, new long[]{1, 1, PREDICTOR_WIDTH})) {
                    Map<String, OnnxTensor> inputs = new HashMap<>();
                    inputs.put("x", x);
                    inputs.put("h.1", h);
                    inputs.put("c.1", c);
                    try (OrtSession.Result outputs = decoder.run(inputs)) {
                        prediction = toArray(output(outputs, "dec").getFloatBuffer());
                        nextHidden = toArray(output(outputs, "h").getFloatBuffer());
                        nextCell = toArray(output(outputs, "c").getFloatBuffer());
                    }
                }

                float[] encoderFrame = new float[ENCODER_WIDTH];
                for (int channel = 0; channel < ENCODER_WIDTH; channel++) {
                    encoderFrame[channel] = encoded[channel * encodedFrames + frame];
                }
                int token;
                try (OnnxTensor enc = floatTensor(encoderFrame,
                             new long[]{1, ENCODER_WIDTH, 1});
                     OnnxTensor dec = floatTensor(prediction,
                             new long[]{1, PREDICTOR_WIDTH, 1})) {
                    Map<String, OnnxTensor> inputs = new HashMap<>();
                    inputs.put("enc", enc);
                    inputs.put("dec", dec);
                    try (OrtSession.Result outputs = joint.run(inputs)) {
                        FloatBuffer logits = output(outputs, "joint").getFloatBuffer();
                        token = argmax(logits);
                    }
                }
                if (token == blank) break;
                tokens.add(token);
                lastLabel = token;
                hidden = nextHidden;
                cell = nextCell;
                hasState = true;
            }
        }
        return tokenizer.decode(tokens);
    }

    static Features logMel(float[] samples) {
        if (samples.length < WIN_LENGTH) {
            throw new IllegalArgumentException("запись слишком короткая");
        }
        int frames = (samples.length - WIN_LENGTH) / HOP_LENGTH + 1;
        float[] filters = melFilterbank();
        float[] window = new float[WIN_LENGTH];
        for (int i = 0; i < window.length; i++) {
            window[i] = (float) (0.5 - 0.5 * Math.cos(2.0 * Math.PI * i / WIN_LENGTH));
        }
        float[] values = new float[N_MELS * frames];
        float[] spectrum = new float[N_FFT];
        FloatFFT_1D fft = new FloatFFT_1D(N_FFT);
        for (int frame = 0; frame < frames; frame++) {
            int offset = frame * HOP_LENGTH;
            for (int i = 0; i < N_FFT; i++) spectrum[i] = samples[offset + i] * window[i];
            fft.realForward(spectrum);
            for (int mel = 0; mel < N_MELS; mel++) {
                float power = spectrum[0] * spectrum[0] * filters[mel];
                for (int frequency = 1; frequency < N_FFT / 2; frequency++) {
                    float real = spectrum[2 * frequency];
                    float imaginary = spectrum[2 * frequency + 1];
                    power += (real * real + imaginary * imaginary)
                            * filters[frequency * N_MELS + mel];
                }
                power += spectrum[1] * spectrum[1]
                        * filters[(N_FFT / 2) * N_MELS + mel];
                values[mel * frames + frame] = (float) Math.log(Math.max(1e-9, Math.min(1e9, power)));
            }
        }
        return new Features(values, frames);
    }

    private static float[] melFilterbank() {
        float[] frequencies = new float[N_FFT / 2 + 1];
        for (int i = 0; i < frequencies.length; i++) {
            frequencies[i] = (float) i * SAMPLE_RATE / N_FFT;
        }
        float melMax = hzToMel(SAMPLE_RATE / 2f);
        float[] points = new float[N_MELS + 2];
        for (int i = 0; i < points.length; i++) {
            points[i] = melToHz(melMax * i / (N_MELS + 1));
        }
        float[] filters = new float[frequencies.length * N_MELS];
        for (int frequency = 0; frequency < frequencies.length; frequency++) {
            for (int mel = 0; mel < N_MELS; mel++) {
                float lower = (frequencies[frequency] - points[mel])
                        / (points[mel + 1] - points[mel]);
                float upper = (points[mel + 2] - frequencies[frequency])
                        / (points[mel + 2] - points[mel + 1]);
                filters[frequency * N_MELS + mel] = Math.max(0, Math.min(lower, upper));
            }
        }
        return filters;
    }

    private static float hzToMel(float frequency) {
        return (float) (2595.0 * Math.log10(1.0 + frequency / 700.0));
    }

    private static float melToHz(float mel) {
        return (float) (700.0 * (Math.pow(10.0, mel / 2595.0) - 1.0));
    }

    private OnnxTensor floatTensor(float[] values, long[] shape) throws OrtException {
        ByteBuffer bytes = ByteBuffer.allocateDirect(values.length * Float.BYTES)
                .order(ByteOrder.nativeOrder());
        FloatBuffer buffer = bytes.asFloatBuffer();
        buffer.put(values).rewind();
        return OnnxTensor.createTensor(environment, buffer, shape);
    }

    private OnnxTensor longTensor(long[] values, long[] shape) throws OrtException {
        ByteBuffer bytes = ByteBuffer.allocateDirect(values.length * Long.BYTES)
                .order(ByteOrder.nativeOrder());
        LongBuffer buffer = bytes.asLongBuffer();
        buffer.put(values).rewind();
        return OnnxTensor.createTensor(environment, buffer, shape);
    }

    private static OnnxTensor output(OrtSession.Result result, String name) {
        OnnxValue value = result.get(name).orElseThrow(
                () -> new IllegalStateException("модель не вернула " + name));
        if (!(value instanceof OnnxTensor)) {
            throw new IllegalStateException(name + " не является тензором");
        }
        return (OnnxTensor) value;
    }

    private static float[] toArray(FloatBuffer buffer) {
        if (buffer == null) throw new IllegalStateException("ожидался float-тензор");
        float[] values = new float[buffer.remaining()];
        buffer.get(values);
        return values;
    }

    private static int argmax(FloatBuffer values) {
        if (values == null || !values.hasRemaining()) {
            throw new IllegalStateException("модель вернула пустые logits");
        }
        int best = 0;
        float bestValue = values.get();
        int index = 1;
        while (values.hasRemaining()) {
            float value = values.get();
            if (Float.compare(value, bestValue) > 0) {
                best = index;
                bestValue = value;
            }
            index++;
        }
        return best;
    }

    @Override
    public void close() {
        closeSession(joint);
        closeSession(decoder);
        closeSession(encoder);
    }

    private static void closeSession(OrtSession session) {
        try {
            session.close();
        } catch (OrtException ignored) {
        }
    }

    static final class Features {
        final float[] values;
        final int frames;

        Features(float[] values, int frames) {
            this.values = values;
            this.frames = frames;
        }
    }
}
