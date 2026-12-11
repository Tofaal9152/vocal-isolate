package com.vocalisolate.app;

import android.content.ContentResolver;
import android.content.res.AssetFileDescriptor;
import android.media.AudioFormat;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;
import android.os.Build;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;

import java.io.Closeable;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import java.util.function.DoubleConsumer;

final class AudioFiles {
    static final int SAMPLE_RATE = 44_100;
    private static final int CHANNELS = 2;
    private static final int FLOAT_FRAME_BYTES = CHANNELS * Float.BYTES;
    private static final int WAV_FRAME_BYTES = CHANNELS * Short.BYTES;
    private static final int BUFFER_BYTES = 64 * 1024;
    private static final String MIME_RAW = "audio/raw";

    private AudioFiles() {
    }

    static void decode(ContentResolver resolver, Uri source, File pcm, BooleanSupplier cancelled,
                       DoubleConsumer progress) throws IOException {
        MediaExtractor extractor = new MediaExtractor();
        File localCopy = null;
        boolean outputStarted = false;
        boolean complete = false;
        try {
            checkCancelled(cancelled);
            progress.accept(0);
            try (AssetFileDescriptor descriptor = resolver.openAssetFileDescriptor(source, "r")) {
                if (descriptor == null) {
                    throw new IOException("The selected audio file could not be opened.");
                }
                if (isSeekable(descriptor)) {
                    setDataSource(extractor, descriptor);
                } else {
                    localCopy = File.createTempFile("song-source-", ".media", pcm.getParentFile());
                    copyToLocalFile(descriptor, localCopy, cancelled);
                    extractor.setDataSource(localCopy.getAbsolutePath());
                }
            }

            MediaFormat track = selectAudioTrack(extractor);
            String mime = track.getString(MediaFormat.KEY_MIME);
            long durationUs = track.containsKey(MediaFormat.KEY_DURATION)
                    ? track.getLong(MediaFormat.KEY_DURATION) : 0;
            outputStarted = true;
            try (PcmSink sink = new PcmSink(pcm)) {
                DecodedAudio audio = new DecodedAudio(sink, durationUs, progress);
                if (MIME_RAW.equals(mime)) {
                    readRawTrack(extractor, track, audio, cancelled);
                } else {
                    decodeCompressedTrack(extractor, mime, track, audio, cancelled);
                }
                audio.finish();
                if (sink.framesWritten == 0) {
                    throw new IOException("The selected file contains no playable audio.");
                }
            }
            checkCancelled(cancelled);
            complete = true;
            progress.accept(1);
        } catch (SecurityException exception) {
            throw new IOException("The selected audio file is no longer accessible.", exception);
        } finally {
            extractor.release();
            if (localCopy != null) {
                localCopy.delete();
            }
            if (outputStarted && !complete) {
                pcm.delete();
            }
        }
    }

    private static boolean isSeekable(AssetFileDescriptor descriptor) {
        try {
            Os.lseek(descriptor.getFileDescriptor(), 0, OsConstants.SEEK_CUR);
            return true;
        } catch (ErrnoException exception) {
            return false;
        }
    }

    private static void setDataSource(MediaExtractor extractor, AssetFileDescriptor descriptor)
            throws IOException {
        try {
            extractor.setDataSource(descriptor);
        } catch (IOException exception) {
            throw new IOException("Android could not read this audio file format.", exception);
        }
    }

    private static void copyToLocalFile(AssetFileDescriptor descriptor, File localCopy,
                                        BooleanSupplier cancelled) throws IOException {
        try (InputStream input = descriptor.createInputStream();
             FileOutputStream output = new FileOutputStream(localCopy)) {
            byte[] data = new byte[BUFFER_BYTES];
            int count;
            while ((count = input.read(data)) != -1) {
                checkCancelled(cancelled);
                output.write(data, 0, count);
            }
            checkCancelled(cancelled);
        }
    }

    private static MediaFormat selectAudioTrack(MediaExtractor extractor) throws IOException {
        for (int index = 0; index < extractor.getTrackCount(); index++) {
            MediaFormat format = extractor.getTrackFormat(index);
            String mime = format.getString(MediaFormat.KEY_MIME);
            if (mime != null && mime.startsWith("audio/")) {
                extractor.selectTrack(index);
                return format;
            }
        }
        throw new IOException("There is no audio track in the selected file.");
    }

    private static void readRawTrack(MediaExtractor extractor, MediaFormat format, DecodedAudio audio,
                                     BooleanSupplier cancelled) throws IOException {
        audio.setFormat(format);
        int initialCapacity = Math.max(BUFFER_BYTES, intValue(format, MediaFormat.KEY_MAX_INPUT_SIZE,
                BUFFER_BYTES));
        ByteBuffer data = ByteBuffer.allocateDirect(Math.min(initialCapacity, 4 * 1024 * 1024));
        while (true) {
            checkCancelled(cancelled);
            if (Build.VERSION.SDK_INT >= 28) {
                long sampleSize = extractor.getSampleSize();
                if (sampleSize > 4 * 1024 * 1024) {
                    throw new IOException("A block of PCM audio is too large to decode.");
                }
                if (sampleSize > data.capacity()) {
                    data = ByteBuffer.allocateDirect((int) sampleSize);
                }
            }
            data.clear();
            int size = extractor.readSampleData(data, 0);
            if (size < 0) {
                return;
            }
            if (size > data.capacity()) {
                throw new IOException("A block of PCM audio is too large to decode.");
            }
            data.limit(size);
            data.position(0);
            audio.accept(data);
            extractor.advance();
        }
    }

    private static void decodeCompressedTrack(MediaExtractor extractor, String mime, MediaFormat track,
                                              DecodedAudio audio, BooleanSupplier cancelled)
            throws IOException {
        MediaCodec codec;
        try {
            codec = MediaCodec.createDecoderByType(mime);
        } catch (IOException | IllegalArgumentException exception) {
            throw new IOException("This Android device cannot decode the selected audio format.",
                    exception);
        }
        try {
            codec.configure(track, null, null, 0);
            codec.start();
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            boolean inputEnded = false;
            boolean outputEnded = false;
            long lastActivity = SystemClock.elapsedRealtime();
            while (!outputEnded) {
                checkCancelled(cancelled);
                if (!inputEnded) {
                    int inputIndex = codec.dequeueInputBuffer(5_000);
                    if (inputIndex >= 0) {
                        inputEnded = queueInput(extractor, codec, inputIndex);
                        lastActivity = SystemClock.elapsedRealtime();
                    }
                }
                int index = codec.dequeueOutputBuffer(info, 5_000);
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    audio.setFormat(codec.getOutputFormat());
                    lastActivity = SystemClock.elapsedRealtime();
                } else if (index >= 0) {
                    try {
                        if (info.size > 0 && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                            if (audio.format == null) {
                                audio.setFormat(codec.getOutputFormat());
                            }
                            ByteBuffer output = codec.getOutputBuffer(index);
                            if (output == null) {
                                throw new IOException("The audio decoder returned an empty buffer.");
                            }
                            output.limit(info.offset + info.size);
                            output.position(info.offset);
                            audio.accept(output);
                        }
                    } finally {
                        codec.releaseOutputBuffer(index, false);
                    }
                    outputEnded = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    lastActivity = SystemClock.elapsedRealtime();
                } else if (SystemClock.elapsedRealtime() - lastActivity > 30_000) {
                    throw new IOException("The Android audio decoder stopped responding.");
                }
            }
        } catch (CancellationException exception) {
            throw exception;
        } catch (IllegalArgumentException | IllegalStateException exception) {
            throw new IOException("Android could not decode the selected audio file.", exception);
        } finally {
            codec.release();
        }
    }

    private static boolean queueInput(MediaExtractor extractor, MediaCodec codec, int index)
            throws IOException {
        ByteBuffer input = codec.getInputBuffer(index);
        if (input == null) {
            throw new IOException("The Android audio decoder did not accept input.");
        }
        input.clear();
        if (Build.VERSION.SDK_INT >= 28 && extractor.getSampleSize() > input.capacity()) {
            throw new IOException("A block of audio is too large for the Android decoder.");
        }
        int size = extractor.readSampleData(input, 0);
        if (size < 0) {
            codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
            return true;
        }
        int sampleFlags = extractor.getSampleFlags();
        if ((sampleFlags & MediaExtractor.SAMPLE_FLAG_ENCRYPTED) != 0) {
            throw new IOException("This audio file is copy-protected.");
        }
        int flags = (sampleFlags & MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME) != 0
                ? MediaCodec.BUFFER_FLAG_PARTIAL_FRAME : 0;
        codec.queueInputBuffer(index, 0, size, extractor.getSampleTime(), flags);
        extractor.advance();
        return false;
    }

    private static int intValue(MediaFormat format, String key, int fallback) {
        return format.containsKey(key) ? format.getInteger(key) : fallback;
    }

    private static void checkCancelled(BooleanSupplier cancelled) {
        if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted()) {
            throw new CancellationException();
        }
    }

    private static final class DecodedAudio {
        private final PcmSink sink;
        private final long durationUs;
        private final DoubleConsumer progress;
        private PcmFormat format;
        private Resampler resampler;
        private int percent;

        DecodedAudio(PcmSink sink, long durationUs, DoubleConsumer progress) {
            this.sink = sink;
            this.durationUs = durationUs;
            this.progress = progress;
        }

        void setFormat(MediaFormat mediaFormat) throws IOException {
            PcmFormat next = new PcmFormat(mediaFormat);
            if (format == null || format.sampleRate != next.sampleRate) {
                finish();
                resampler = next.sampleRate == SAMPLE_RATE ? null : new Resampler(next.sampleRate, sink);
            }
            format = next;
        }

        void accept(ByteBuffer data) throws IOException {
            data.order(ByteOrder.nativeOrder());
            if (data.remaining() % format.frameBytes != 0) {
                throw new IOException("The audio decoder returned an incomplete PCM frame.");
            }
            while (data.hasRemaining()) {
                float left;
                float right;
                if (format.channels <= 2) {
                    left = format.readSample(data);
                    right = format.channels == 1 ? left : format.readSample(data);
                } else {
                    left = 0;
                    right = 0;
                    for (int channel = 0; channel < format.channels; channel++) {
                        float sample = format.readSample(data);
                        left += sample * format.leftWeights[channel];
                        right += sample * format.rightWeights[channel];
                    }
                }
                if (resampler == null) {
                    sink.write(left, right);
                } else {
                    resampler.write(left, right);
                }
            }
            if (durationUs > 0) {
                int nextPercent = (int) Math.min(99,
                        (sink.framesWritten * 100_000_000.0) / (SAMPLE_RATE * (double) durationUs));
                if (nextPercent > percent) {
                    progress.accept(nextPercent / 100.0);
                    percent = nextPercent;
                }
            }
        }

        void finish() throws IOException {
            if (resampler != null) {
                resampler.finish();
            }
        }
    }

    private static final class PcmFormat {
        private static final int LEFT = AudioFormat.CHANNEL_OUT_FRONT_LEFT;
        private static final int RIGHT = AudioFormat.CHANNEL_OUT_FRONT_RIGHT;
        private static final int CENTER = AudioFormat.CHANNEL_OUT_FRONT_CENTER;
        private static final int LFE = AudioFormat.CHANNEL_OUT_LOW_FREQUENCY;
        private static final int BACK_LEFT = AudioFormat.CHANNEL_OUT_BACK_LEFT;
        private static final int BACK_RIGHT = AudioFormat.CHANNEL_OUT_BACK_RIGHT;
        private static final int BACK_CENTER = AudioFormat.CHANNEL_OUT_BACK_CENTER;
        private static final int SIDE_LEFT = AudioFormat.CHANNEL_OUT_SIDE_LEFT;
        private static final int SIDE_RIGHT = AudioFormat.CHANNEL_OUT_SIDE_RIGHT;
        private static final float SURROUND_GAIN = 0.70710677f;
        final int sampleRate;
        final int channels;
        final int frameBytes;
        final int encoding;
        final float[] leftWeights;
        final float[] rightWeights;

        PcmFormat(MediaFormat format) throws IOException {
            sampleRate = intValue(format, MediaFormat.KEY_SAMPLE_RATE, 0);
            channels = intValue(format, MediaFormat.KEY_CHANNEL_COUNT, 0);
            encoding = intValue(format, MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT);
            if (sampleRate < 1000 || sampleRate > 768_000 || channels < 1 || channels > 32) {
                throw new IOException("The decoded audio has an unsupported sample rate or channel count.");
            }
            int sampleBytes;
            switch (encoding) {
                case AudioFormat.ENCODING_PCM_8BIT: sampleBytes = 1; break;
                case AudioFormat.ENCODING_PCM_16BIT: sampleBytes = 2; break;
                case AudioFormat.ENCODING_PCM_24BIT_PACKED: sampleBytes = 3; break;
                case AudioFormat.ENCODING_PCM_32BIT:
                case AudioFormat.ENCODING_PCM_FLOAT: sampleBytes = 4; break;
                default: throw new IOException("The decoded audio uses an unsupported PCM encoding.");
            }
            frameBytes = sampleBytes * channels;
            leftWeights = new float[channels];
            rightWeights = new float[channels];
            if (channels > 2) {
                fillWeights(intValue(format, MediaFormat.KEY_CHANNEL_MASK, 0));
            }
        }

        private void fillWeights(int mask) {
            if (Integer.bitCount(mask) != channels) {
                switch (channels) {
                    case 3: mask = LEFT | RIGHT | CENTER; break;
                    case 4: mask = LEFT | RIGHT | BACK_LEFT | BACK_RIGHT; break;
                    case 5: mask = LEFT | RIGHT | CENTER | BACK_LEFT | BACK_RIGHT; break;
                    case 6: mask = LEFT | RIGHT | CENTER | LFE | BACK_LEFT | BACK_RIGHT; break;
                    case 7: mask = LEFT | RIGHT | CENTER | LFE | BACK_CENTER | SIDE_LEFT | SIDE_RIGHT; break;
                    case 8: mask = LEFT | RIGHT | CENTER | LFE | BACK_LEFT | BACK_RIGHT | SIDE_LEFT | SIDE_RIGHT; break;
                    default:
                        Arrays.fill(leftWeights, 1f / channels);
                        Arrays.fill(rightWeights, 1f / channels);
                        return;
                }
            }
            float leftSum = 0;
            float rightSum = 0;
            for (int channel = 0; channel < channels; channel++) {
                int position = Integer.lowestOneBit(mask);
                mask &= ~position;
                switch (position) {
                    case LEFT: leftWeights[channel] = 1; break;
                    case RIGHT: rightWeights[channel] = 1; break;
                    case BACK_LEFT:
                    case SIDE_LEFT:
                    case AudioFormat.CHANNEL_OUT_FRONT_LEFT_OF_CENTER:
                    case AudioFormat.CHANNEL_OUT_TOP_FRONT_LEFT:
                    case AudioFormat.CHANNEL_OUT_TOP_BACK_LEFT: leftWeights[channel] = SURROUND_GAIN; break;
                    case BACK_RIGHT:
                    case SIDE_RIGHT:
                    case AudioFormat.CHANNEL_OUT_FRONT_RIGHT_OF_CENTER:
                    case AudioFormat.CHANNEL_OUT_TOP_FRONT_RIGHT:
                    case AudioFormat.CHANNEL_OUT_TOP_BACK_RIGHT: rightWeights[channel] = SURROUND_GAIN; break;
                    case CENTER:
                    case BACK_CENTER:
                        leftWeights[channel] = SURROUND_GAIN;
                        rightWeights[channel] = SURROUND_GAIN;
                        break;
                    default:
                        leftWeights[channel] = 0.5f;
                        rightWeights[channel] = 0.5f;
                        break;
                }
                leftSum += leftWeights[channel];
                rightSum += rightWeights[channel];
            }
            float scale = 1f / Math.max(1f, Math.max(leftSum, rightSum));
            for (int channel = 0; channel < channels; channel++) {
                leftWeights[channel] *= scale;
                rightWeights[channel] *= scale;
            }
        }

        float readSample(ByteBuffer data) {
            switch (encoding) {
                case AudioFormat.ENCODING_PCM_8BIT:
                    return ((data.get() & 0xff) - 128) / 128f;
                case AudioFormat.ENCODING_PCM_16BIT:
                    return data.getShort() / 32_768f;
                case AudioFormat.ENCODING_PCM_24BIT_PACKED:
                    int low = data.get() & 0xff;
                    int middle = data.get() & 0xff;
                    int high = data.get();
                    return ((high << 16) | (middle << 8) | low) / 8_388_608f;
                case AudioFormat.ENCODING_PCM_32BIT:
                    return data.getInt() / 2_147_483_648f;
                default:
                    float value = data.getFloat();
                    return Float.isFinite(value) ? Math.max(-1f, Math.min(1f, value)) : 0;
            }
        }
    }

    private static final class PcmSink implements Closeable {
        private final FileOutputStream output;
        private final ByteBuffer data = ByteBuffer.allocate(BUFFER_BYTES).order(ByteOrder.LITTLE_ENDIAN);
        long framesWritten;

        PcmSink(File file) throws IOException {
            output = new FileOutputStream(file);
        }

        void write(float left, float right) throws IOException {
            if (data.remaining() < FLOAT_FRAME_BYTES) {
                flush();
            }
            data.putFloat(left);
            data.putFloat(right);
            framesWritten++;
        }

        private void flush() throws IOException {
            output.write(data.array(), 0, data.position());
            data.clear();
        }

        @Override
        public void close() throws IOException {
            try (output) {
                flush();
            }
        }
    }

    /** Streaming windowed-sinc interpolation, with an antialiasing filter when downsampling. */
    private static final class Resampler {
        private static final int PHASES = 256;
        private static final int RING_SIZE = 512;
        private final int inputRate;
        private final PcmSink output;
        private final int radius;
        private final float[][] filters;
        private final float[] left = new float[RING_SIZE];
        private final float[] right = new float[RING_SIZE];
        private long inputFrames;
        private long outputFrames;
        private long nextPosition;
        private float firstLeft;
        private float firstRight;

        Resampler(int inputRate, PcmSink output) {
            this.inputRate = inputRate;
            this.output = output;
            double ratio = (double) inputRate / SAMPLE_RATE;
            radius = Math.min(RING_SIZE / 4, (int) Math.ceil(16 * Math.max(1.0, ratio)));
            filters = new float[PHASES][2 * radius];
            double cutoff = 0.96 * Math.min(1.0, 1.0 / ratio);
            for (int phase = 0; phase < PHASES; phase++) {
                float[] filter = filters[phase];
                double fraction = (double) phase / PHASES;
                double sum = 0;
                for (int tap = 0; tap < filter.length; tap++) {
                    double distance = tap - radius + 1 - fraction;
                    double windowPhase = Math.PI * distance / radius;
                    double window = 0.42 + 0.5 * Math.cos(windowPhase) + 0.08 * Math.cos(2 * windowPhase);
                    double sinc = distance == 0 ? cutoff : Math.sin(Math.PI * cutoff * distance)
                            / (Math.PI * distance);
                    filter[tap] = (float) (sinc * window);
                    sum += filter[tap];
                }
                for (int tap = 0; tap < filter.length; tap++) {
                    filter[tap] /= (float) sum;
                }
            }
        }

        void write(float leftSample, float rightSample) throws IOException {
            if (inputFrames == 0) {
                firstLeft = leftSample;
                firstRight = rightSample;
            }
            int slot = (int) inputFrames & (RING_SIZE - 1);
            left[slot] = leftSample;
            right[slot] = rightSample;
            inputFrames++;
            while (nextPosition / SAMPLE_RATE + radius < inputFrames) {
                writeNext();
            }
        }

        void finish() throws IOException {
            if (inputFrames == 0) {
                return;
            }
            long expectedCount = Math.max(1, Math.round(inputFrames * (double) SAMPLE_RATE / inputRate));
            while (outputFrames < expectedCount) {
                writeNext();
            }
        }

        private void writeNext() throws IOException {
            long center = nextPosition / SAMPLE_RATE;
            int phase = (int) ((nextPosition % SAMPLE_RATE) * PHASES / SAMPLE_RATE);
            float[] filter = filters[phase];
            float leftSample = 0;
            float rightSample = 0;
            long first = center - radius + 1;
            long last = inputFrames - 1;
            if (first >= 0 && first + filter.length - 1 <= last) {
                for (int tap = 0; tap < filter.length; tap++) {
                    int slot = (int) (first + tap) & (RING_SIZE - 1);
                    leftSample += left[slot] * filter[tap];
                    rightSample += right[slot] * filter[tap];
                }
            } else {
                for (int tap = 0; tap < filter.length; tap++) {
                    long frame = first + tap;
                    int slot = (int) Math.min(last, frame) & (RING_SIZE - 1);
                    leftSample += (frame < 0 ? firstLeft : left[slot]) * filter[tap];
                    rightSample += (frame < 0 ? firstRight : right[slot]) * filter[tap];
                }
            }
            output.write(leftSample, rightSample);
            outputFrames++;
            nextPosition += inputRate;
        }
    }

    static final class PcmReader implements Closeable {
        private final RandomAccessFile file;
        private final long frames;
        private final ByteBuffer data = ByteBuffer.allocate(BUFFER_BYTES).order(ByteOrder.LITTLE_ENDIAN);

        PcmReader(File pcm) throws IOException {
            long length = pcm.length();
            if (length % FLOAT_FRAME_BYTES != 0) {
                throw new IOException("The decoded audio file is incomplete.");
            }
            file = new RandomAccessFile(pcm, "r");
            frames = length / FLOAT_FRAME_BYTES;
        }

        long frames() {
            return frames;
        }

        /** Reads a window, supplying zeros for frames outside the source. */
        void read(long start, int count, float[] left, float[] right, int offset) throws IOException {
            checkRange(left, right, offset, count);
            if (count == 0) {
                return;
            }
            if (start >= frames || start <= -(long) count) {
                fillZeros(left, right, offset, offset + count);
                return;
            }
            int leading = (int) Math.max(0, -start);
            long first = Math.max(0, start);
            int available = (int) Math.min(count - leading, frames - first);
            int position = offset + leading;
            fillZeros(left, right, offset, position);
            file.seek(first * FLOAT_FRAME_BYTES);
            while (available > 0) {
                int block = Math.min(data.capacity() / FLOAT_FRAME_BYTES, available);
                file.readFully(data.array(), 0, block * FLOAT_FRAME_BYTES);
                data.clear();
                for (int end = position + block; position < end; position++) {
                    left[position] = data.getFloat();
                    right[position] = data.getFloat();
                }
                available -= block;
            }
            fillZeros(left, right, position, offset + count);
        }

        private static void fillZeros(float[] left, float[] right, int from, int to) {
            Arrays.fill(left, from, to, 0);
            Arrays.fill(right, from, to, 0);
        }

        @Override
        public void close() throws IOException {
            file.close();
        }
    }

    static final class WavWriter implements Closeable {
        private static final long MAX_DATA_BYTES = 0xffff_ffffL - 36;
        private final RandomAccessFile file;
        private final ByteBuffer data = ByteBuffer.allocate(BUFFER_BYTES).order(ByteOrder.LITTLE_ENDIAN);
        private long dataBytes;
        private boolean closed;

        WavWriter(File output) throws IOException {
            file = new RandomAccessFile(output, "rw");
            try {
                file.setLength(0);
                writeHeader();
            } catch (IOException exception) {
                try {
                    file.close();
                } catch (IOException closeException) {
                    exception.addSuppressed(closeException);
                }
                throw exception;
            }
        }

        void write(float[] left, float[] right, int offset, int count) throws IOException {
            checkRange(left, right, offset, count);
            if (closed) {
                throw new IOException("The WAV output is already closed.");
            }
            if (dataBytes + count * (long) WAV_FRAME_BYTES > MAX_DATA_BYTES) {
                throw new IOException("The vocals exceed the size limit for a WAV file.");
            }
            for (int index = offset, end = offset + count; index < end; index++) {
                if (data.remaining() < WAV_FRAME_BYTES) {
                    flush();
                }
                data.putShort(toPcm16(left[index]));
                data.putShort(toPcm16(right[index]));
                dataBytes += WAV_FRAME_BYTES;
            }
        }

        private static short toPcm16(float value) {
            int pcm = Math.round(value * 32_768f);
            return (short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, pcm));
        }

        private void flush() throws IOException {
            file.write(data.array(), 0, data.position());
            data.clear();
        }

        private void writeHeader() throws IOException {
            ByteBuffer header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
            header.putInt(0x46464952); // RIFF
            header.putInt((int) (36 + dataBytes));
            header.putInt(0x45564157); // WAVE
            header.putInt(0x20746d66); // fmt
            header.putInt(16);
            header.putShort((short) 1);
            header.putShort((short) CHANNELS);
            header.putInt(SAMPLE_RATE);
            header.putInt(SAMPLE_RATE * WAV_FRAME_BYTES);
            header.putShort((short) WAV_FRAME_BYTES);
            header.putShort((short) (Short.BYTES * Byte.SIZE));
            header.putInt(0x61746164); // data
            header.putInt((int) dataBytes);
            file.write(header.array());
        }

        @Override
        public void close() throws IOException {
            if (closed) {
                return;
            }
            closed = true;
            try (RandomAccessFile output = file) {
                flush();
                output.seek(0);
                writeHeader();
            }
        }
    }

    private static void checkRange(float[] left, float[] right, int offset, int count) {
        if (offset < 0 || count < 0 || offset > left.length - count || offset > right.length - count) {
            throw new IndexOutOfBoundsException("Audio buffer range is outside the channel arrays.");
        }
    }
}
