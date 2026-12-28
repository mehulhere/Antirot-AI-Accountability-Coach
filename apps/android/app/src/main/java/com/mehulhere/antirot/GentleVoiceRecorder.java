package com.mehulhere.antirot;

import android.content.Context;
import android.media.MediaRecorder;
import android.os.Handler;
import android.os.Looper;

import java.io.File;
import java.io.IOException;

public class GentleVoiceRecorder {
    private static final long MINIMUM_CLIP_MS = 10_000;
    private static final long PREFERRED_CLIP_MS = 30_000;
    private static final long HARD_CLIP_MS = 60_000;
    private static final long SETTLED_SILENCE_MS = 1_500;
    private static final int GENTLE_AMPLITUDE = 1_200;

    private final Context context;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private MediaRecorder recorder;
    private File currentFile;
    private long startedAtMs;
    private long lastVoiceAtMs;
    private SegmentCallback callback;
    private boolean recording = false;

    private final Runnable vadTick = new Runnable() {
        @Override
        public void run() {
            evaluateVad();
        }
    };

    public GentleVoiceRecorder(Context context) {
        this.context = context.getApplicationContext();
    }

    public boolean isRecording() {
        return recording;
    }

    public void start(SegmentCallback callback) throws IOException {
        stopTimer();
        File file = File.createTempFile("antirot-voice-", ".m4a", context.getCacheDir());
        MediaRecorder pendingRecorder = null;
        try {
            pendingRecorder = new MediaRecorder();
            pendingRecorder.setAudioSource(MediaRecorder.AudioSource.MIC);
            pendingRecorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
            pendingRecorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
            pendingRecorder.setAudioSamplingRate(44_100);
            pendingRecorder.setAudioChannels(1);
            pendingRecorder.setAudioEncodingBitRate(96_000);
            pendingRecorder.setOutputFile(file.getAbsolutePath());
            pendingRecorder.prepare();
            pendingRecorder.start();
        } catch (IOException | RuntimeException error) {
            try {
                if (pendingRecorder != null) {
                    pendingRecorder.release();
                }
            } catch (RuntimeException releaseError) {
                error.addSuppressed(releaseError);
            } finally {
                file.delete();
            }
            throw error;
        }
        recorder = pendingRecorder;
        currentFile = file;
        long now = android.os.SystemClock.elapsedRealtime();
        startedAtMs = now;
        lastVoiceAtMs = now;
        this.callback = callback;
        recording = true;
        handler.postDelayed(vadTick, 250);
    }

    public File stop() {
        if (!recording) {
            return null;
        }
        stopTimer();
        File file = currentFile;
        try {
            recorder.stop();
        } catch (RuntimeException ignored) {
            if (file != null) {
                file.delete();
            }
            file = null;
        }
        try {
            recorder.release();
        } catch (RuntimeException error) {
            android.util.Log.w("AntirotVoice", "Recorder release failed.");
        }
        recorder = null;
        currentFile = null;
        callback = null;
        recording = false;
        if (file != null && file.length() == 0) {
            file.delete();
            return null;
        }
        return file;
    }

    private void evaluateVad() {
        if (!recording || recorder == null) {
            return;
        }

        long now = android.os.SystemClock.elapsedRealtime();
        long elapsed = now - startedAtMs;
        if (elapsed >= HARD_CLIP_MS) {
            finishSegment();
            return;
        }
        int amplitude = 0;
        try {
            amplitude = recorder.getMaxAmplitude();
        } catch (RuntimeException ignored) {
            amplitude = 0;
        }

        if (amplitude >= GENTLE_AMPLITUDE) {
            lastVoiceAtMs = now;
            handler.postDelayed(vadTick, 250);
            return;
        }

        long silence = now - lastVoiceAtMs;
        boolean settledSilence = silence >= SETTLED_SILENCE_MS;
        boolean shouldFlush = (elapsed >= PREFERRED_CLIP_MS && settledSilence) ||
                (elapsed >= MINIMUM_CLIP_MS && settledSilence);

        if (shouldFlush) {
            finishSegment();
            return;
        }

        handler.postDelayed(vadTick, 250);
    }

    private void finishSegment() {
        SegmentCallback savedCallback = callback;
        File file = stop();
        if (savedCallback != null) {
            savedCallback.onSegmentReady(file);
        }
    }

    private void stopTimer() {
        handler.removeCallbacks(vadTick);
    }

    public interface SegmentCallback {
        void onSegmentReady(File file);
    }
}
