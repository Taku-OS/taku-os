// SPDX-License-Identifier: Apache-2.0
package org.agentos.assistant;

import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.media.AudioFormat;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;
import android.os.CancellationSignal;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;
import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.Buffer;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

/** Caller must bind the selected URI or attachment to the confirmed request before decoding. */
final class SongAudioDecoder {
    private static final long MAX_SPOOL = 80L * 1024 * 1024;
    // A provider or native extractor may ignore interruption. Bound both the wait and the
    // number of stuck operations, and let each worker close its own native resources.
    private static final ThreadPoolExecutor WORKERS = new ThreadPoolExecutor(
            0, 2, 10, TimeUnit.SECONDS, new SynchronousQueue<>(),
            task -> new Thread(task, "song-audio-decode"));
    private final CancellationSignal cancellation = new CancellationSignal();
    private final SongAudioPcm samples;
    private final AtomicReference<short[]> result = new AtomicReference<>();
    private volatile boolean decoding;

    private SongAudioDecoder(int seconds) throws SongFailure {
        samples = new SongAudioPcm(seconds);
    }

    static short[] decode(Context context, Uri uri, int seconds) throws SongFailure {
        if (uri == null || !"content".equals(uri.getScheme()) || uri.getAuthority() == null
                || uri.getAuthority().isEmpty()) throw new SongFailure("open", "SONG_FILE_ACCESS_DENIED");
        return new SongAudioDecoder(seconds).run(decoder -> {
            try (AssetFileDescriptor asset = context.getContentResolver()
                    .openAssetFileDescriptor(uri, "r", decoder.cancellation)) {
                if (asset == null) throw new IOException();
                decoder.readAsset(context, asset);
            }
        });
    }

    interface VerifiedSource { void copyTo(RandomAccessFile copy) throws SongFailure; }

    static short[] decodeAttachment(Context context, VerifiedSource source, int seconds) throws SongFailure {
        return new SongAudioDecoder(seconds).run(decoder -> {
            File cache = context.getCacheDir();
            if (cache == null || !cache.isDirectory()) throw new IOException();
            File tmp = File.createTempFile("song-attachment-", ".tmp", cache);
            try (RandomAccessFile copy = new RandomAccessFile(tmp, "rw")) {
                Files.delete(tmp.toPath());
                source.copyTo(copy);
                decoder.extract(copy.getFD(), 0, copy.length());
            } finally {
                Files.deleteIfExists(tmp.toPath());
            }
        });
    }

    private interface Source {
        void read(SongAudioDecoder decoder) throws IOException, ErrnoException, SongFailure;
    }

    private short[] run(Source source) throws SongFailure {
        checkCancelled();
        Future<?> work;
        try {
            work = WORKERS.submit(() -> {
                try (samples) {
                    checkCancelled();
                    source.read(this);
                    checkCancelled();
                    // Publication can race cancellation. Whichever side sees both wipes the samples.
                    result.set(samples.finish());
                    if (cancellation.isCanceled()) clearResult();
                    return null;
                }
            });
        } catch (RejectedExecutionException busy) {
            throw new SongFailure("open", "SONG_FILE_BUSY");
        }
        try {
            work.get(12, TimeUnit.SECONDS);
            return result.getAndSet(null);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw cancelled();
        } catch (TimeoutException timeout) {
            throw decoding ? new SongFailure("decode", "SONG_DECODE_TIMEOUT")
                    : new SongFailure("open", "SONG_FILE_TIMEOUT");
        } catch (ExecutionException failed) {
            Throwable cause = failed.getCause();
            if (cause instanceof SongFailure failure) throw failure;
            if (cause instanceof SecurityException) throw new SongFailure("open", "SONG_FILE_ACCESS_DENIED");
            if (cause instanceof MediaCodec.CryptoException) throw protectedAudio();
            throw decoding ? decodeFailed() : new SongFailure("open", "SONG_FILE_OPEN_FAILED");
        } finally {
            if (work.cancel(true)) cancellation.cancel();
            clearResult();
        }
    }

    private void clearResult() {
        short[] abandoned = result.getAndSet(null);
        if (abandoned != null) Arrays.fill(abandoned, (short) 0);
    }

    private void readAsset(Context context, AssetFileDescriptor asset)
            throws ErrnoException, IOException, SongFailure {
        checkCancelled();
        FileDescriptor fd = asset.getFileDescriptor();
        long offset = asset.getStartOffset(), length = asset.getLength();
        if (offset < 0 || length < -1 || (length < 0 && offset != 0) || length > Long.MAX_VALUE - offset) {
            throw new IOException();
        }
        try {
            Os.lseek(fd, 0, OsConstants.SEEK_CUR);
        } catch (ErrnoException error) {
            if (error.errno != OsConstants.ESPIPE || offset != 0) throw error;
            spool(context.getCacheDir(), asset, length);
            return;
        }
        extract(fd, offset, length);
    }

    private void spool(File cache, AssetFileDescriptor asset, long length)
            throws IOException, ErrnoException, SongFailure {
        if (length > MAX_SPOOL) throw new SongFailure("open", "SONG_FILE_TOO_LARGE");
        if (cache == null || !cache.isDirectory()) throw new IOException();
        File tmp = File.createTempFile("song-audio-", ".tmp", cache);
        try (RandomAccessFile copy = new RandomAccessFile(tmp, "rw")) {
            // Unlink before writing. Even a process death cannot leave audio in the cache.
            Files.delete(tmp.toPath());
            FileDescriptor fd = asset.getFileDescriptor();
            int flags = Os.fcntlInt(fd, OsConstants.F_GETFL, 0);
            Os.fcntlInt(fd, OsConstants.F_SETFL, flags | OsConstants.O_NONBLOCK);
            StructPollfd poll = new StructPollfd();
            poll.fd = fd;
            poll.events = (short) OsConstants.POLLIN;
            StructPollfd[] watched = {poll};
            long limit = length < 0 ? MAX_SPOOL + 1 : length;
            byte[] buffer = new byte[64 * 1024];
            long total = 0;
            try {
                while (total < limit) {
                    checkCancelled();
                    try {
                        if (Os.poll(watched, 100) == 0) continue;
                    } catch (ErrnoException interrupted) {
                        if (interrupted.errno == OsConstants.EINTR) continue;
                        throw interrupted;
                    }
                    int count;
                    try {
                        count = Os.read(fd, buffer, 0, (int) Math.min(buffer.length, limit - total));
                    } catch (ErrnoException busy) {
                        if (busy.errno == OsConstants.EAGAIN) continue;
                        throw busy;
                    }
                    if (count == 0) {
                        asset.getParcelFileDescriptor().checkError();
                        if (length >= 0) throw new IOException();
                        break;
                    }
                    total += count;
                    if (total > MAX_SPOOL) throw new SongFailure("open", "SONG_FILE_TOO_LARGE");
                    copy.write(buffer, 0, count);
                }
            } finally {
                Arrays.fill(buffer, (byte) 0);
            }
            extract(copy.getFD(), 0, total);
        } finally {
            Files.deleteIfExists(tmp.toPath());
        }
    }

    private void extract(FileDescriptor fd, long offset, long length) throws IOException, SongFailure {
        checkCancelled();
        decoding = true;
        if (length == 0) throw decodeFailed();
        MediaExtractor extractor = new MediaExtractor();
        try {
            if (length < 0) extractor.setDataSource(fd);
            else extractor.setDataSource(fd, offset, length);
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat format = extractor.getTrackFormat(i);
                String mime = format.getString(MediaFormat.KEY_MIME);
                if (mime == null || !mime.startsWith("audio/")) continue;
                extractor.selectTrack(i);
                if (MediaFormat.MIMETYPE_AUDIO_RAW.equals(mime)) readRaw(extractor, format);
                else decompress(extractor, format, mime);
                return;
            }
            throw new SongFailure("decode", "SONG_NO_AUDIO_TRACK");
        } finally {
            extractor.release();
        }
    }

    private void readRaw(MediaExtractor extractor, MediaFormat format) throws SongFailure {
        ByteBuffer buffer = ByteBuffer.allocate(256 * 1024);
        try {
            while (!samples.full()) {
                checkCancelled();
                ((Buffer) buffer).clear();
                int size = readPacket(extractor, buffer);
                if (size < 0) break;
                ((Buffer) buffer).position(0);
                ((Buffer) buffer).limit(size);
                append(buffer, format);
                if (samples.full() || !extractor.advance()) break;
            }
        } finally {
            Arrays.fill(buffer.array(), (byte) 0);
        }
    }

    private void decompress(MediaExtractor extractor, MediaFormat format, String mime) throws SongFailure {
        MediaCodec codec;
        try {
            codec = MediaCodec.createDecoderByType(mime);
        } catch (IOException | IllegalArgumentException unavailable) {
            throw new SongFailure("decode", "SONG_AUDIO_UNSUPPORTED");
        }
        try {
            codec.configure(format, null, null, 0);
            codec.start();
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            boolean eos = false;
            while (!samples.full()) {
                checkCancelled();
                if (!eos) {
                    int index = codec.dequeueInputBuffer(5_000);
                    if (index >= 0) {
                        int size = readPacket(extractor, codec.getInputBuffer(index));
                        eos = size < 0;
                        codec.queueInputBuffer(index, 0, Math.max(size, 0), eos ? 0 : extractor.getSampleTime(),
                                eos ? MediaCodec.BUFFER_FLAG_END_OF_STREAM : 0);
                        if (!eos) extractor.advance();
                    }
                }
                int index = codec.dequeueOutputBuffer(info, 5_000);
                if (index < 0) continue;
                try {
                    if (info.size > 0 && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        // Android sets the position and limit to this frame's valid range.
                        // Per-buffer format reflects decoder changes including HE-AAC upsampling.
                        ByteBuffer data = codec.getOutputBuffer(index);
                        if (data == null || data.remaining() != info.size) throw decodeFailed();
                        append(data, codec.getOutputFormat(index));
                    }
                } finally {
                    codec.releaseOutputBuffer(index, false);
                }
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break;
            }
        } finally {
            codec.release();
        }
    }

    private static int readPacket(MediaExtractor extractor, ByteBuffer buffer) throws SongFailure {
        long size = extractor.getSampleSize();
        if (size < 0) return -1;
        if ((extractor.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_ENCRYPTED) != 0) throw protectedAudio();
        if (buffer == null || size > buffer.capacity()) throw decodeFailed();
        int read = extractor.readSampleData(buffer, 0);
        if (read != size) throw decodeFailed();
        return read;
    }

    private void append(ByteBuffer data, MediaFormat format) throws SongFailure {
        samples.append(data, format.getInteger(MediaFormat.KEY_SAMPLE_RATE),
                format.getInteger(MediaFormat.KEY_CHANNEL_COUNT),
                format.getInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT));
    }

    private void checkCancelled() throws SongFailure {
        if (Thread.currentThread().isInterrupted() || cancellation.isCanceled()) throw cancelled();
    }

    private SongFailure cancelled() {
        return new SongFailure(decoding ? "decode" : "open", "SONG_CANCELLED");
    }

    private static SongFailure protectedAudio() {
        return new SongFailure("decode", "SONG_AUDIO_PROTECTED");
    }

    private static SongFailure decodeFailed() {
        return new SongFailure("decode", "SONG_DECODE_FAILED");
    }
}
