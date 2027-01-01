package com.limelight.binding.audio;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.media.MediaRecorder;
import android.os.Build;

import androidx.core.content.ContextCompat;

import com.limelight.LimeLog;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Random;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Streams mono 48 kHz Opus microphone audio to Lumax's host-wide UDP microphone receiver
 * (base_port + 12, default 48001). Wire format matches Lumax src/mic_stream.h:
 *   [0]    flags = 0
 *   [1]    packet_type = 0x61
 *   [2..3] sequence_number (uint16 LE)
 *   [4..7] timestamp_ms (uint32 LE)
 *   [8..11] ssrc (uint32 LE)
 *   [12..] bare Opus packet (no Ogg framing, no codec description)
 */
public class LumaxMicStreamer {
    private static final int SAMPLE_RATE = 48000;
    private static final int CHANNEL_CONFIG = AudioFormat.CHANNEL_IN_MONO;
    private static final int AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT;
    private static final int FRAME_MS = 20;
    private static final int FRAME_SAMPLES = SAMPLE_RATE * FRAME_MS / 1000; // 960
    private static final int FRAME_BYTES = FRAME_SAMPLES * 2; // 1920 bytes PCM16
    private static final int OPUS_BITRATE = 32000;
    private static final byte PACKET_TYPE_MIC = 0x61;
    private static final int HEADER_SIZE = 12;

    private final Context context;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private Thread worker;

    public LumaxMicStreamer(Context context) {
        this.context = context.getApplicationContext();
    }

    public boolean hasMicPermission() {
        return ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED;
    }

    public synchronized void start(final String host, final int port) {
        if (running.get() || host == null || host.isEmpty() || port <= 0) {
            return;
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            LimeLog.info("LumaxMicStreamer skipped: requires Android 10+ for MediaCodec Opus encoder");
            return;
        }
        if (!hasMicPermission()) {
            LimeLog.info("LumaxMicStreamer skipped: RECORD_AUDIO permission not granted");
            return;
        }

        running.set(true);
        worker = new Thread(() -> runLoop(host, port), "LumaxMicStreamer");
        worker.setPriority(Thread.MAX_PRIORITY - 1);
        worker.start();
    }

    public synchronized void stop() {
        if (!running.getAndSet(false)) {
            return;
        }
        if (worker != null) {
            worker.interrupt();
            try {
                worker.join(800);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            worker = null;
        }
    }

    private void runLoop(String host, int port) {
        AudioRecord recorder = null;
        MediaCodec encoder = null;
        DatagramSocket socket = null;

        try {
            InetAddress targetAddr = InetAddress.getByName(host);
            socket = new DatagramSocket();

            int minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL_CONFIG, AUDIO_FORMAT);
            int recBufSize = Math.max(minBuf, FRAME_BYTES * 4);
            recorder = new AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    SAMPLE_RATE,
                    CHANNEL_CONFIG,
                    AUDIO_FORMAT,
                    recBufSize
            );
            if (recorder.getState() != AudioRecord.STATE_INITIALIZED) {
                LimeLog.warning("LumaxMicStreamer: AudioRecord failed to initialize");
                return;
            }

            MediaFormat format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, SAMPLE_RATE, 1);
            format.setInteger(MediaFormat.KEY_BIT_RATE, OPUS_BITRATE);
            format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, FRAME_BYTES * 2);

            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS);
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            encoder.start();
            recorder.startRecording();

            LimeLog.info("LumaxMicStreamer active -> " + host + ":" + port + " (48kHz mono Opus)");

            byte[] pcmBuf = new byte[FRAME_BYTES];
            byte[] packetBuf = new byte[HEADER_SIZE + 4096];
            ByteBuffer headerView = ByteBuffer.wrap(packetBuf, 0, HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN);
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();

            int seq = 0;
            int ssrc = new Random().nextInt();
            long startNs = System.nanoTime();

            while (running.get() && !Thread.currentThread().isInterrupted()) {
                int read = 0;
                while (read < FRAME_BYTES && running.get()) {
                    int r = recorder.read(pcmBuf, read, FRAME_BYTES - read);
                    if (r > 0) {
                        read += r;
                    } else if (r < 0) {
                        LimeLog.warning("LumaxMicStreamer: AudioRecord read error " + r);
                        return;
                    }
                }
                if (!running.get()) break;

                // Apply gentle +6 dB (2x) clamped gain for clearer far-field speech recognition
                for (int i = 0; i + 1 < FRAME_BYTES; i += 2) {
                    int lo = pcmBuf[i] & 0xFF;
                    int hi = pcmBuf[i + 1]; // sign-extended
                    int sample = (hi << 8) | lo;
                    sample *= 2;
                    if (sample > 32767) sample = 32767;
                    else if (sample < -32768) sample = -32768;
                    pcmBuf[i] = (byte) (sample & 0xFF);
                    pcmBuf[i + 1] = (byte) ((sample >> 8) & 0xFF);
                }

                int inIdx = encoder.dequeueInputBuffer(10000);
                if (inIdx >= 0) {
                    ByteBuffer inBuf = encoder.getInputBuffer(inIdx);
                    if (inBuf != null) {
                        inBuf.clear();
                        inBuf.put(pcmBuf, 0, FRAME_BYTES);
                        long ptsUs = (System.nanoTime() - startNs) / 1000L;
                        encoder.queueInputBuffer(inIdx, 0, FRAME_BYTES, ptsUs, 0);
                    }
                }

                while (running.get()) {
                    int outIdx = encoder.dequeueOutputBuffer(info, 0);
                    if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                        break;
                    } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        continue;
                    } else if (outIdx >= 0) {
                        ByteBuffer outBuf = encoder.getOutputBuffer(outIdx);
                        if (outBuf != null && info.size > 0 && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                            int payloadLen = Math.min(info.size, packetBuf.length - HEADER_SIZE);
                            outBuf.position(info.offset);
                            outBuf.limit(info.offset + payloadLen);
                            outBuf.get(packetBuf, HEADER_SIZE, payloadLen);

                            int tsMs = (int) ((System.nanoTime() - startNs) / 1_000_000L);
                            headerView.clear();
                            headerView.put((byte) 0);               // flags
                            headerView.put(PACKET_TYPE_MIC);        // packet_type = 0x61
                            headerView.putShort((short) (seq++ & 0xFFFF)); // seq LE
                            headerView.putInt(tsMs);                // timestamp_ms LE
                            headerView.putInt(ssrc);                // ssrc LE

                            DatagramPacket dp = new DatagramPacket(packetBuf, HEADER_SIZE + payloadLen, targetAddr, port);
                            socket.send(dp);
                        }
                        encoder.releaseOutputBuffer(outIdx, false);
                    }
                }
            }
        } catch (Throwable t) {
            LimeLog.warning("LumaxMicStreamer stopped with error: " + t.getMessage());
        } finally {
            try { if (recorder != null) { recorder.stop(); recorder.release(); } } catch (Throwable ignored) {}
            try { if (encoder != null) { encoder.stop(); encoder.release(); } } catch (Throwable ignored) {}
            try { if (socket != null) { socket.close(); } } catch (Throwable ignored) {}
            LimeLog.info("LumaxMicStreamer stopped");
        }
    }
}
