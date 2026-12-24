package com.flavio26.bluetalkie;

import android.annotation.SuppressLint;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.media.audiofx.AutomaticGainControl;
import android.media.audiofx.NoiseSuppressor;
import android.os.Process;

/** Micrófono (solo mientras se pulsa el PTT) y altavoz continuo alimentado por el Mixer. */
@SuppressLint("MissingPermission")
final class AudioIO {
    interface MicSink { void onMicFrame(short[] pcm, int level); }

    private final Mixer mixer;
    private volatile boolean playing, recording;
    private Thread playThread, recThread;
    private volatile int rxLevel;

    AudioIO(Mixer mixer) { this.mixer = mixer; }

    int rxLevel() { return rxLevel; }
    boolean isRecording() { return recording; }

    synchronized void startPlayback() {
        if (playing) return;
        playing = true;
        playThread = new Thread(new Runnable() { public void run() { playLoop(); } }, "audio-out");
        playThread.start();
    }

    synchronized void stopPlayback() {
        playing = false;
        if (playThread != null) playThread.interrupt();
        playThread = null;
    }

    private void playLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
        int min = AudioTrack.getMinBufferSize(Mixer.RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
        int size = Math.max(min, Mixer.FRAME * 2 * 3);
        AudioTrack track = null;
        try {
            track = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                    .setAudioFormat(new AudioFormat.Builder()
                            .setSampleRate(Mixer.RATE).setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                    .setBufferSizeInBytes(size)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                    .build();
            track.play();
            short[] buf = new short[Mixer.FRAME];
            while (playing) {
                mixer.mix(buf);
                rxLevel = mixer.level();
                track.write(buf, 0, buf.length); // bloquea al ritmo del altavoz
            }
        } catch (Throwable e) {
            playing = false;
        } finally {
            if (track != null) { try { track.stop(); } catch (Throwable ignored) {} track.release(); }
        }
    }

    /** Empieza a grabar; cada 40 ms entrega un bloque al sink. */
    synchronized boolean startMic(final MicSink sink) {
        if (recording) return true;
        recording = true;
        final boolean[] ok = { true };
        recThread = new Thread(new Runnable() {
            public void run() {
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
                AudioRecord rec = null;
                NoiseSuppressor ns = null; AutomaticGainControl agc = null;
                try {
                    int min = AudioRecord.getMinBufferSize(Mixer.RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
                    rec = new AudioRecord(MediaRecorder.AudioSource.MIC, Mixer.RATE, AudioFormat.CHANNEL_IN_MONO,
                            AudioFormat.ENCODING_PCM_16BIT, Math.max(min, Mixer.FRAME * 2 * 4));
                    if (rec.getState() != AudioRecord.STATE_INITIALIZED) throw new IllegalStateException("mic");
                    int sid = rec.getAudioSessionId();
                    if (NoiseSuppressor.isAvailable()) { ns = NoiseSuppressor.create(sid); if (ns != null) ns.setEnabled(true); }
                    if (AutomaticGainControl.isAvailable()) { agc = AutomaticGainControl.create(sid); if (agc != null) agc.setEnabled(true); }
                    rec.startRecording();
                    while (recording) {
                        short[] pcm = new short[Mixer.FRAME];
                        int got = 0;
                        while (got < Mixer.FRAME && recording) {
                            int n = rec.read(pcm, got, Mixer.FRAME - got);
                            if (n < 0) throw new IllegalStateException("read " + n);
                            got += n;
                        }
                        if (got == Mixer.FRAME) sink.onMicFrame(pcm, Mixer.level(pcm, Mixer.FRAME));
                    }
                } catch (Throwable e) {
                    ok[0] = false;
                } finally {
                    recording = false;
                    if (ns != null) ns.release();
                    if (agc != null) agc.release();
                    if (rec != null) { try { rec.stop(); } catch (Throwable ignored) {} rec.release(); }
                }
            }
        }, "audio-in");
        recThread.start();
        return ok[0];
    }

    synchronized void stopMic() { recording = false; recThread = null; }
}
