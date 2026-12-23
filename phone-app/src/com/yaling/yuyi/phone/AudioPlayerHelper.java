package com.yaling.yuyi.phone;

import android.media.MediaPlayer;
import android.os.Handler;
import android.os.Looper;

import java.io.File;

/**
 * Lightweight audio playback helper allowing 1-tap jump to any recording chunk + second offset.
 */
public class AudioPlayerHelper {

    public interface Callback {
        void onStateChanged(boolean playing, String title, int posMs, int durationMs);
    }

    private MediaPlayer player;
    private String currentPath = "";
    private String currentTitle = "";
    private final Callback callback;
    private final Handler handler = new Handler(Looper.getMainLooper());

    public AudioPlayerHelper(Callback callback) {
        this.callback = callback;
    }

    public void playAt(String filePath, int offsetSec, String title) {
        File f = new File(filePath);
        if (!f.exists()) return;
        try {
            if (player != null && currentPath.equals(filePath)) {
                player.seekTo(Math.max(0, offsetSec * 1000));
                if (!player.isPlaying()) player.start();
                currentTitle = title;
                startTicker();
                return;
            }
            stop();
            player = new MediaPlayer();
            player.setDataSource(filePath);
            player.prepare();
            if (offsetSec > 0) {
                player.seekTo(Math.min(offsetSec * 1000, Math.max(0, player.getDuration() - 500)));
            }
            player.setOnCompletionListener(mp -> notifyState(false));
            player.start();
            currentPath = filePath;
            currentTitle = title;
            startTicker();
        } catch (Throwable ignored) {
            stop();
        }
    }

    public void togglePause() {
        if (player == null) return;
        try {
            if (player.isPlaying()) {
                player.pause();
                notifyState(false);
            } else {
                player.start();
                startTicker();
            }
        } catch (Throwable ignored) {
        }
    }

    public void seekTo(int posMs) {
        if (player == null) return;
        try {
            int dur = player.getDuration();
            int clamped = Math.max(0, dur > 0 ? Math.min(posMs, dur) : posMs);
            player.seekTo(clamped);
            notifyState(player.isPlaying());
        } catch (Throwable ignored) {
        }
    }

    public void seekBy(int deltaMs) {
        if (player == null) return;
        try {
            seekTo(player.getCurrentPosition() + deltaMs);
        } catch (Throwable ignored) {
        }
    }

    public void stop() {
        handler.removeCallbacks(ticker);
        if (player != null) {
            try {
                player.stop();
            } catch (Throwable ignored) {
            }
            try {
                player.release();
            } catch (Throwable ignored) {
            }
            player = null;
        }
        currentPath = "";
        notifyState(false);
    }

    private void startTicker() {
        handler.removeCallbacks(ticker);
        handler.post(ticker);
    }

    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            if (player != null) {
                try {
                    boolean playing = player.isPlaying();
                    notifyState(playing);
                    if (playing) {
                        handler.postDelayed(this, 250);
                    }
                } catch (Throwable ignored) {
                }
            }
        }
    };

    private void notifyState(boolean playing) {
        if (callback == null) return;
        int pos = 0;
        int dur = 0;
        if (player != null) {
            try {
                pos = player.getCurrentPosition();
                dur = player.getDuration();
            } catch (Throwable ignored) {
            }
        }
        callback.onStateChanged(playing, currentTitle, pos, dur);
    }
}
