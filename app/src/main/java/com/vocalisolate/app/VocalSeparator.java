package com.vocalisolate.app;

import android.content.res.AssetFileDescriptor;
import android.content.res.AssetManager;

import org.jtransforms.fft.FloatFFT_1D;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.channels.FileChannel;
import java.util.Arrays;
import java.util.Collections;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import java.util.function.DoubleConsumer;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;

final class VocalSeparator {
    private static final int FFT_SIZE = 7680;
    private static final int FFT_HALF = FFT_SIZE / 2;
    private static final int HOP = 1024;
    private static final int BINS = 3072;
    private static final int MODEL_FRAMES = 96;
    private static final int CHUNK = (MODEL_FRAMES - 1) * HOP;
    private static final int EDGE = 8 * HOP;
    private static final int OVERLAP = 12 * HOP;
    private static final int VALID = CHUNK - 2 * EDGE;
    private static final int STEP = VALID - OVERLAP;
    private static final int PLANE = BINS * MODEL_FRAMES;
    private static final long[] SHAPE = {1, 4, BINS, MODEL_FRAMES};

    private final FloatFFT_1D fft = new FloatFFT_1D(FFT_SIZE);
    private final float[] fftBuffer = new float[FFT_SIZE];
    private final float[] window = new float[FFT_SIZE];
    private final float[] windowSum = new float[CHUNK];
    private final float[] fade = new float[OVERLAP];

    private VocalSeparator() {
        for (int i = 0; i < FFT_SIZE; i++) {
            window[i] = (float) (0.5 - 0.5 * Math.cos(2 * Math.PI * i / FFT_SIZE));
        }
        for (int frame = 0; frame < MODEL_FRAMES; frame++) {
            int start = frame * HOP - FFT_HALF;
            for (int i = Math.max(0, -start); i < Math.min(FFT_SIZE, CHUNK - start); i++) {
                windowSum[start + i] += window[i] * window[i];
            }
        }
        for (int i = 0; i < OVERLAP; i++) {
            fade[i] = (float) (0.5 - 0.5 * Math.cos(Math.PI * i / (OVERLAP - 1)));
        }
    }

    static void isolate(AssetManager assets, File pcm, File output, BooleanSupplier cancelled,
                        DoubleConsumer progress) throws IOException, OrtException {
        checkCancelled(cancelled);
        OrtEnvironment environment = OrtEnvironment.getEnvironment();
        FloatBuffer input = tensorBuffer();
        FloatBuffer prediction = tensorBuffer();
        int threads = Math.max(1, Math.min(4, Runtime.getRuntime().availableProcessors()));
        try (OrtSession.SessionOptions options = new OrtSession.SessionOptions()) {
            options.setIntraOpNumThreads(threads);
            options.addConfigEntry("session.intra_op.allow_spinning", "0");
            options.setCPUArenaAllocator(false);
            options.setMemoryPatternOptimization(false);
            try (OrtSession model = environment.createSession(mapModel(assets), options);
                 OnnxTensor inputTensor = OnnxTensor.createTensor(environment, input, SHAPE);
                 OnnxTensor outputTensor = OnnxTensor.createTensor(environment, prediction, SHAPE);
                 AudioFiles.PcmReader reader = new AudioFiles.PcmReader(pcm);
                 AudioFiles.WavWriter writer = new AudioFiles.WavWriter(output)) {
                Map<String, OnnxTensor> inputs = Collections.singletonMap(
                        model.getInputNames().iterator().next(), inputTensor);
                Map<String, OnnxTensor> outputs = Collections.singletonMap(
                        model.getOutputNames().iterator().next(), outputTensor);
                new VocalSeparator().process(reader, writer, model, inputs, outputs, input,
                        prediction, cancelled, progress);
            }
        }
    }

    private void process(AudioFiles.PcmReader reader, AudioFiles.WavWriter writer, OrtSession model,
                         Map<String, OnnxTensor> inputs, Map<String, OnnxTensor> outputs,
                         FloatBuffer input, FloatBuffer prediction, BooleanSupplier cancelled,
                         DoubleConsumer progress) throws IOException, OrtException {
        float[] left = new float[CHUNK];
        float[] right = new float[CHUNK];
        float[] previousLeft = new float[OVERLAP];
        float[] previousRight = new float[OVERLAP];
        // Transpose the FFT frames into the model's [channel, frequency, time] order.
        float[] spectrum = new float[4 * PLANE];
        long total = reader.frames();
        if (total == 0) {
            throw new IOException("This file has no audio samples.");
        }
        for (long start = 0; start < total; start += STEP) {
            checkCancelled(cancelled);
            reader.read(start - EDGE, CHUNK, left, right, 0);
            encode(left, spectrum, 0);
            encode(right, spectrum, 2 * PLANE);
            input.rewind();
            input.put(spectrum).rewind();

            checkCancelled(cancelled);
            try (OrtSession.Result result = model.run(inputs, outputs)) {
                prediction.rewind();
                prediction.get(spectrum);
            }
            checkCancelled(cancelled);

            synthesize(spectrum, 0, left);
            synthesize(spectrum, 2 * PLANE, right);
            int valid = (int) Math.min(total - start, VALID);
            if (start > 0) {
                for (int i = 0; i < OVERLAP; i++) {
                    float newWeight = fade[i];
                    left[EDGE + i] = previousLeft[i] * (1 - newWeight) + left[EDGE + i] * newWeight;
                    right[EDGE + i] = previousRight[i] * (1 - newWeight) + right[EDGE + i] * newWeight;
                }
            }
            boolean last = total - start <= VALID;
            int count = last ? valid : STEP;
            writer.write(left, right, EDGE, count);
            progress.accept((start + count) / (double) total);
            if (last) {
                return;
            }
            System.arraycopy(left, EDGE + STEP, previousLeft, 0, OVERLAP);
            System.arraycopy(right, EDGE + STEP, previousRight, 0, OVERLAP);
        }
    }

    private void encode(float[] samples, float[] spectrum, int base) {
        Arrays.fill(spectrum, base, base + 3 * MODEL_FRAMES, 0);
        Arrays.fill(spectrum, base + PLANE, base + PLANE + 3 * MODEL_FRAMES, 0);
        for (int frame = 0; frame < MODEL_FRAMES; frame++) {
            int start = frame * HOP - FFT_HALF;
            for (int i = 0; i < FFT_SIZE; i++) {
                int index = start + i;
                if (index < 0) {
                    index = -index;
                } else if (index >= CHUNK) {
                    index = 2 * CHUNK - index - 2;
                }
                fftBuffer[i] = samples[index] * window[i];
            }
            fft.realForward(fftBuffer);
            for (int bin = 3; bin < BINS; bin++) {
                int index = base + bin * MODEL_FRAMES + frame;
                spectrum[index] = fftBuffer[2 * bin];
                spectrum[index + PLANE] = fftBuffer[2 * bin + 1];
            }
        }
    }

    private void synthesize(float[] spectrum, int base, float[] samples) {
        Arrays.fill(samples, 0);
        for (int frame = 0; frame < MODEL_FRAMES; frame++) {
            fftBuffer[0] = spectrum[base + frame];
            fftBuffer[1] = 0; // The model has no Nyquist bin.
            for (int bin = 1; bin < BINS; bin++) {
                int index = base + bin * MODEL_FRAMES + frame;
                fftBuffer[2 * bin] = spectrum[index];
                fftBuffer[2 * bin + 1] = spectrum[index + PLANE];
            }
            Arrays.fill(fftBuffer, 2 * BINS, FFT_SIZE, 0);
            fft.realInverse(fftBuffer, true);
            int start = frame * HOP - FFT_HALF;
            for (int i = Math.max(0, -start); i < Math.min(FFT_SIZE, CHUNK - start); i++) {
                samples[start + i] += fftBuffer[i] * window[i];
            }
        }
        for (int i = EDGE; i < CHUNK - EDGE; i++) {
            samples[i] *= 1.021f / windowSum[i];
        }
    }

    private static FloatBuffer tensorBuffer() {
        return ByteBuffer.allocateDirect(Float.BYTES * 4 * PLANE)
                .order(ByteOrder.nativeOrder()).asFloatBuffer();
    }

    private static ByteBuffer mapModel(AssetManager assets) throws IOException {
        try (AssetFileDescriptor asset = assets.openFd("vocals.onnx");
             FileInputStream stream = asset.createInputStream()) {
            return stream.getChannel().map(FileChannel.MapMode.READ_ONLY,
                    asset.getStartOffset(), asset.getLength());
        }
    }

    private static void checkCancelled(BooleanSupplier cancelled) {
        if (cancelled.getAsBoolean()) {
            throw new CancellationException();
        }
    }
}
