// SPDX-License-Identifier: Apache-2.0
package org.agentos.assistant;

import android.media.AudioFormat;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/** Bounded PCM conversion. The caller owns (and must clear) the returned mono samples. */
final class SongAudioPcm implements AutoCloseable {
    private static final int RATE = 16_000;
    private static final int MIN_RATE = 8_000;
    private static final int MAX_RATE = 192_000;
    private final int seconds;
    private short[] mono;
    private int rate;
    private int frames;

    SongAudioPcm(int seconds) throws SongFailure {
        if (seconds < 5 || seconds > 10) throw new SongFailure("validate", "SONG_INVALID_DURATION");
        this.seconds = seconds;
    }

    boolean full() {
        return mono != null && frames == mono.length;
    }

    void append(ByteBuffer pcm, int sampleRate, int channels, int encoding) throws SongFailure {
        if (sampleRate < MIN_RATE || sampleRate > MAX_RATE || channels < 1 || channels > 8) {
            throw unsupported();
        }
        int bytes = switch (encoding) {
            case AudioFormat.ENCODING_PCM_8BIT -> 1;
            case AudioFormat.ENCODING_PCM_16BIT -> 2;
            case AudioFormat.ENCODING_PCM_24BIT_PACKED -> 3;
            case AudioFormat.ENCODING_PCM_32BIT, AudioFormat.ENCODING_PCM_FLOAT -> 4;
            default -> throw unsupported();
        };
        if (pcm.remaining() % (bytes * channels) != 0) {
            throw new SongFailure("decode", "SONG_DECODE_FAILED");
        }
        if (!pcm.hasRemaining()) return;
        // Trust the first actual output buffer, never the compressed track's nominal rate.
        if (mono == null) {
            rate = sampleRate;
            mono = new short[rate * seconds];
        } else if (rate != sampleRate) {
            throw unsupported(); // A discontinuity must not retime the preceding samples.
        }
        pcm.order(ByteOrder.LITTLE_ENDIAN);
        while (pcm.hasRemaining() && !full()) {
            int sum = 0;
            for (int c = 0; c < channels; c++) {
                sum += switch (encoding) {
                    case AudioFormat.ENCODING_PCM_8BIT -> ((pcm.get() & 255) - 128) << 8;
                    case AudioFormat.ENCODING_PCM_16BIT -> pcm.getShort();
                    case AudioFormat.ENCODING_PCM_24BIT_PACKED -> {
                        pcm.get(); // Drop the least significant byte of the packed sample.
                        yield pcm.getShort();
                    }
                    case AudioFormat.ENCODING_PCM_32BIT -> pcm.getInt() >> 16;
                    case AudioFormat.ENCODING_PCM_FLOAT -> {
                        float sample = pcm.getFloat();
                        if (!Float.isFinite(sample)) throw new SongFailure("decode", "SONG_DECODE_FAILED");
                        yield clip(sample * 32768.0);
                    }
                    default -> throw unsupported();
                };
            }
            mono[frames++] = (short) (sum / channels);
        }
    }

    short[] finish() throws SongFailure {
        if (frames == 0) throw new SongFailure("decode", "SONG_DECODE_FAILED");
        if (frames < rate * 5) throw new SongFailure("decode", "SONG_AUDIO_TOO_SHORT");
        short[] output = resample(mono, frames, rate);
        if (tooQuiet(output, sumSquares(output))) {
            Arrays.fill(output, (short) 0);
            throw new SongFailure("decode", "SONG_AUDIO_SILENT");
        }
        return output;
    }

    @Override public void close() {
        if (mono != null) Arrays.fill(mono, (short) 0);
    }

    // Ignore DC offset. A constant signal, even full-scale unsigned PCM, carries no music.
    static boolean tooQuiet(short[] pcm, long energy) {
        long sum = 0;
        for (short sample : pcm) sum += sample;
        double mean = sum / (double) pcm.length;
        return energy < (64 + mean * mean) * pcm.length; // RMS below 8, about -72 dBFS.
    }

    static long sumSquares(short[] pcm) {
        long sum = 0;
        for (short sample : pcm) sum += (long) sample * sample;
        return sum;
    }

    // A Hann-windowed sinc cuts off at 90% of the lower Nyquist frequency. Tabulate the
    // symmetric kernel once so neither file nor microphone resampling needs per-tap trig.
    private static final int RADIUS = 12;
    private static final int STEPS = 1024;
    private static final double[] FILTER = filter();

    private static double[] filter() {
        double[] taps = new double[RADIUS * STEPS + 1];
        taps[0] = 1;
        for (int i = 1; i < taps.length; i++) {
            double x = Math.PI * i / STEPS;
            taps[i] = Math.sin(0.9 * x) / (0.9 * x) * (0.5 + 0.5 * Math.cos(x / RADIUS));
        }
        return taps;
    }

    static short[] resample(short[] mono, int frames, int sampleRate) throws SongFailure {
        if (sampleRate < MIN_RATE || sampleRate > MAX_RATE || frames < 1
                || frames > sampleRate * 10 || frames > mono.length) throw unsupported();
        if (sampleRate == RATE) return Arrays.copyOf(mono, frames);
        double step = sampleRate / (double) RATE;
        double width = Math.max(1.0, step);
        double radius = RADIUS * width;
        short[] result = new short[(int) Math.round(frames / step)];
        for (int i = 0; i < result.length; i++) {
            double center = i * step;
            int first = Math.max(0, (int) Math.ceil(center - radius));
            int last = Math.min(frames - 1, (int) Math.floor(center + radius));
            double sum = 0, weight = 0;
            for (int j = first; j <= last; j++) {
                int tap = (int) (Math.abs(j - center) * STEPS / width + 0.5);
                sum += mono[j] * FILTER[tap];
                weight += FILTER[tap];
            }
            result[i] = clip(sum / weight);
        }
        return result;
    }

    private static short clip(double value) {
        return (short) Math.round(Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, value)));
    }

    private static SongFailure unsupported() {
        return new SongFailure("decode", "SONG_AUDIO_UNSUPPORTED");
    }
}
