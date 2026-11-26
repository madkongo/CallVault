/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.testapp.callsim;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.AudioTrack;

/** The test app's capture and player (debug only). One reader thread and one writer thread, both stopped by [stop]. */
final class CallSimAudio {

    private static final int RATE = 16_000;

    private volatile boolean running;
    private AudioRecord record;
    private AudioTrack track;
    private Thread reader;
    private Thread writer;

    synchronized boolean startCapture(int source) {
        int min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        try {
            record = new AudioRecord(source, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, Math.max(min, 4096) * 2);
            if (record.getState() != AudioRecord.STATE_INITIALIZED) return false;
            record.startRecording();
        } catch (Throwable t) {
            CallSimActivity.log("capture failed: " + t.getClass().getSimpleName() + ": " + t.getMessage());
            return false;
        }
        running = true;
        final AudioRecord r = record;
        reader = new Thread(() -> {
            short[] buf = new short[1024];
            while (running) {
                if (r.read(buf, 0, buf.length) < 0) break;
            }
        }, "callsim-reader");
        reader.setDaemon(true);
        reader.start();
        return true;
    }

    synchronized boolean startPlayback() {
        try {
            AudioAttributes attrs = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build();
            AudioFormat format = new AudioFormat.Builder()
                .setSampleRate(RATE).setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build();
            int min = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
            track = new AudioTrack.Builder().setAudioAttributes(attrs).setAudioFormat(format)
                .setBufferSizeInBytes(Math.max(min, 4096) * 2).setTransferMode(AudioTrack.MODE_STREAM).build();
            track.play();
        } catch (Throwable t) {
            CallSimActivity.log("play failed: " + t.getClass().getSimpleName() + ": " + t.getMessage());
            return false;
        }
        running = true;
        final AudioTrack t = track;
        writer = new Thread(() -> {
            short[] tone = new short[RATE / 10];
            for (int i = 0; i < tone.length; i++) tone[i] = (short) (Math.sin(2 * Math.PI * 440 * i / RATE) * 800);
            while (running) {
                if (t.write(tone, 0, tone.length) < 0) break;
            }
        }, "callsim-writer");
        writer.setDaemon(true);
        writer.start();
        return true;
    }

    synchronized void stop() {
        running = false;
        if (record != null) { try { record.stop(); } catch (Throwable ignored) { } record.release(); record = null; }
        if (track != null) { try { track.stop(); } catch (Throwable ignored) { } track.release(); track = null; }
        join(reader); join(writer);
        reader = null; writer = null;
    }

    private static void join(Thread t) {
        if (t == null) return;
        try { t.join(1_000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
}
