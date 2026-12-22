// SPDX-License-Identifier: Apache-2.0
package org.agentos.assistant;

import static android.media.AudioFormat.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/** Synthetic samples only. Actual providers, extractor and codec need Android integration tests. */
public final class SongAudioTest {
    private static int checks;

    public static void main(String[] args) throws Exception {
        for (int encoding : new int[] {ENCODING_PCM_8BIT, ENCODING_PCM_16BIT, ENCODING_PCM_24BIT_PACKED,
                ENCODING_PCM_32BIT, ENCODING_PCM_FLOAT}) mixedFrames(encoding);
        for (int rate : new int[] {8_000, 16_000, 22_050, 44_100, 48_000, 96_000, 192_000}) {
            resampling(rate);
        }
        boundaries();
        invalid();
        System.out.println("Song audio PCM checks passed: " + checks);
    }

    private static void mixedFrames(int encoding) throws Exception {
        // Non-zero offset, signed extrema, stereo, interleaved frames and trailing unrelated bytes.
        ByteBuffer data = ByteBuffer.allocateDirect(80_000 * 8 + 16).order(ByteOrder.LITTLE_ENDIAN);
        data.position(7);
        for (int i = 0; i < 80_000; i++) {
            put(data, encoding, i % 2 == 0 ? -32768 : 32512);
            put(data, encoding, 1024);
        }
        data.flip().position(7);
        try (SongAudioPcm pcm = new SongAudioPcm(8)) {
            pcm.append(data.asReadOnlyBuffer(), 16_000, 2, encoding);
            short[] result = pcm.finish();
            check(result.length == 80_000 && !pcm.full(), "5s file should not be padded");
            for (int i = 0; i < result.length; i++) {
                if (result[i] != (i % 2 == 0 ? -15872 : 16768)) throw new AssertionError("encoding " + encoding);
            }
        }
    }

    private static void put(ByteBuffer data, int encoding, int sample) {
        switch (encoding) {
            case ENCODING_PCM_8BIT -> data.put((byte) (128 + (sample >> 8)));
            case ENCODING_PCM_16BIT -> data.putShort((short) sample);
            case ENCODING_PCM_24BIT_PACKED -> data.put((byte) 127).putShort((short) sample);
            case ENCODING_PCM_32BIT -> data.putInt((sample << 16) | 0x1111);
            case ENCODING_PCM_FLOAT -> data.putFloat(sample / 32768f);
            default -> throw new AssertionError();
        }
    }

    private static short[] tone(int rate, int frequency, int seconds) {
        short[] data = new short[rate * seconds];
        for (int i = 0; i < data.length; i++) {
            data[i] = (short) Math.round(16000 * Math.sin(2 * Math.PI * frequency * i / rate));
        }
        return data;
    }

    private static void resampling(int rate) throws Exception {
        short[] input = tone(rate, 1000, 5);
        short[] output = SongAudioPcm.resample(input, input.length, rate);
        short[] reference = tone(16_000, 1000, 5);
        check(output != input && output.length == reference.length, "wrong length or shared buffer " + rate);
        Arrays.fill(input, (short) 0);
        long error = 0;
        for (int i = 64; i < output.length - 64; i++) {
            int delta = output[i] - reference[i];
            error += (long) delta * delta;
        }
        check(error < SongAudioPcm.sumSquares(reference) / 10_000, "pass-band distortion " + rate);
        if (rate >= 44_100) {
            short[] high = tone(rate, 12000, 1);
            short[] filtered = SongAudioPcm.resample(high, high.length, rate);
            long residual = SongAudioPcm.sumSquares(Arrays.copyOfRange(filtered, 64, filtered.length - 64));
            check(residual < 50L * 50 * filtered.length, "12 kHz tone aliases to 4 kHz at " + rate);
        }
    }

    private static void boundaries() throws Exception {
        for (int seconds : new int[] {5, 8, 10}) {
            try (SongAudioPcm pcm = new SongAudioPcm(seconds)) {
                short[] tone = tone(44_100, 440, seconds + 1);
                for (int i = 0; i < tone.length; i += 997) {
                    int count = Math.min(997, tone.length - i);
                    ByteBuffer data = ByteBuffer.allocate(count * 2).order(ByteOrder.LITTLE_ENDIAN);
                    data.asShortBuffer().put(tone, i, count);
                    pcm.append(data, 44_100, 1, ENCODING_PCM_16BIT);
                }
                check(pcm.full() && pcm.finish().length == 16_000 * seconds, "exact frame cap");
            }
        }
        try (SongAudioPcm pcm = new SongAudioPcm(5)) {
            pcm.append(ByteBuffer.allocate((5 * 44_100 - 1) * 2), 44_100, 1, ENCODING_PCM_16BIT);
            fails("SONG_AUDIO_TOO_SHORT", pcm::finish); // Would round up to 80,000 frames.
        }
        for (int level : new int[] {0, 7, 8}) {
            try (SongAudioPcm pcm = new SongAudioPcm(5)) {
                ByteBuffer data = ByteBuffer.allocate(160_000).order(ByteOrder.LITTLE_ENDIAN);
                while (data.hasRemaining()) data.putShort((short) level).putShort((short) -level);
                pcm.append(data.flip(), 16_000, 1, ENCODING_PCM_16BIT);
                if (level < 8) fails("SONG_AUDIO_SILENT", pcm::finish);
                else check(pcm.finish().length == 80_000, "RMS threshold");
            }
        }
        try (SongAudioPcm pcm = new SongAudioPcm(8)) {
            pcm.append(ByteBuffer.allocate(48_000 * 5), 48_000, 1, ENCODING_PCM_8BIT);
            fails("SONG_AUDIO_SILENT", pcm::finish); // Unsigned zero is a constant -32768.
        }
        short[] loud = new short[128_000];
        Arrays.fill(loud, Short.MIN_VALUE);
        check(SongAudioPcm.sumSquares(loud) == 128_000L * 32768 * 32768, "RMS overflow");
    }

    private static void invalid() throws Exception {
        fails("SONG_INVALID_DURATION", () -> new SongAudioPcm(4));
        fails("SONG_INVALID_DURATION", () -> new SongAudioPcm(11));
        try (SongAudioPcm pcm = new SongAudioPcm(5)) {
            fails("SONG_DECODE_FAILED", pcm::finish);
            fails("SONG_DECODE_FAILED", () -> pcm.append(ByteBuffer.allocate(3), 16_000, 1, ENCODING_PCM_16BIT));
            ByteBuffer nan = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putFloat(Float.NaN).flip();
            fails("SONG_DECODE_FAILED", () -> pcm.append(nan, 16_000, 1, ENCODING_PCM_FLOAT));
            for (int[] format : new int[][] {{0, 1, 2}, {Integer.MAX_VALUE, 1, 2}, {16_000, 0, 2},
                    {16_000, Integer.MAX_VALUE, 2}, {16_000, 1, -1}}) {
                fails("SONG_AUDIO_UNSUPPORTED", () -> pcm.append(ByteBuffer.allocate(4),
                        format[0], format[1], format[2]));
            }
        }
    }

    private interface Action { void run() throws Exception; }

    private static void fails(String code, Action action) throws Exception {
        try {
            action.run();
            throw new AssertionError("expected " + code);
        } catch (SongFailure error) {
            String stage = code.equals("SONG_INVALID_DURATION") ? "validate" : "decode";
            check(stage.equals(error.stage) && code.equals(error.code), "unexpected " + error.stage + "/" + error.code);
        }
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
        checks++;
    }
}
