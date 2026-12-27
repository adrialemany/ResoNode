package dev.adrialemany.resonode;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Binder;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.support.v4.media.MediaMetadataCompat;
import android.support.v4.media.session.MediaSessionCompat;
import android.support.v4.media.session.PlaybackStateCompat;
import android.view.KeyEvent;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;
import androidx.media.session.MediaButtonReceiver;

import com.bumptech.glide.Glide;
import com.bumptech.glide.request.target.CustomTarget;
import com.bumptech.glide.request.transition.Transition;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import okhttp3.Interceptor;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

import android.os.SystemClock;

public class MusicService extends Service implements AudioManager.OnAudioFocusChangeListener {

    private static final String CHANNEL_ID = "ResoNodeChannel";
    private static final int NOTIFICATION_ID = 1;
    private static final String PREFS_NAME = "ResoNodeState";

    private MediaPlayer mediaPlayer;
    private MediaSessionCompat mediaSession;
    private AudioManager audioManager;
    private final IBinder binder = new LocalBinder();

    private List<MusicItem> playlist = new ArrayList<>();
    private int currentIndex = -1;
    private long songStartTime = 0;
    private long listenedMs = 0;
    private long playingSince = 0;

    private void startListeningClock() {
        if (playingSince == 0) playingSince = SystemClock.elapsedRealtime();
    }

    private void stopListeningClock() {
        if (playingSince != 0) {
            listenedMs += SystemClock.elapsedRealtime() - playingSince;
            playingSince = 0;
        }
    }

    private void resetListeningClock() {
        listenedMs = 0;
        playingSince = 0;
    }
    private void flushListening(boolean synchronous) {
        stopListeningClock();
        final MusicItem song = getCurrentSong();
        final int seconds = (int) (listenedMs / 1000);
        resetListeningClock();
        clearPendingListen();
        if (song == null || seconds <= 0) return;
        if (!new SessionManager(this).isWrappedEnabled()) return;

        final String name = song.getName();
        final String artist = song.getArtist();
        Runnable save = () -> {
            OfflineDB db = new OfflineDB(getApplicationContext());
            db.logPlay(name, artist, seconds);
            if (!synchronous) syncHistory(getApplicationContext());
        };
        if (synchronous) save.run(); else executor.execute(save);
    }

    private void savePendingListen() {
        MusicItem song = getCurrentSong();
        if (song == null || listenedMs <= 0) return;
        if (!new SessionManager(this).isWrappedEnabled()) return;
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
                .putString("pending_listen_name", song.getName())
                .putString("pending_listen_artist", song.getArtist())
                .putLong("pending_listen_ms", listenedMs)
                .apply();
    }

    private void clearPendingListen() {
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
                .remove("pending_listen_name")
                .remove("pending_listen_artist")
                .remove("pending_listen_ms")
                .apply();
    }

    private void recoverPendingListen() {
        SharedPreferences p = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        final long ms = p.getLong("pending_listen_ms", 0);
        final String name = p.getString("pending_listen_name", null);
        final String artist = p.getString("pending_listen_artist", "");
        clearPendingListen();
        if (!new SessionManager(this).isWrappedEnabled()) {
            executor.execute(() -> new OfflineDB(getApplicationContext()).deleteUnsyncedPlays());
            return;
        }
        if (name == null || ms < 1000) return;
        executor.execute(() -> {
            OfflineDB db = new OfflineDB(getApplicationContext());
            db.logPlay(name, artist, (int) (ms / 1000));
        });
    }
    private String currentUsername = "";
    private boolean resumeOnFocusGain = false;
    private int resumePosition = -1;

    private int failureCount = 0;
    private static final int MAX_RETRIES = 3;
    private int failedSongs = 0;
    private boolean gaveUp = false;
    private static final int MAX_FAILED_SONGS = 3;

    private OnSongChangedListener callback;

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private File tempFile = null;

    private OfflineDB offlineDB;

    private boolean isRepeatOne = false;

    public void toggleRepeatOne() { this.isRepeatOne = !this.isRepeatOne; }
    public boolean isRepeatOneEnabled() { return isRepeatOne; }

    private static class QueuedSong {
        final MusicItem item;
        final String username;
        QueuedSong(MusicItem item, String username) { this.item = item; this.username = username; }
    }

    private final List<QueuedSong> queue = new ArrayList<>();
    private QueuedSong currentQueued = null;
    private Runnable queueListener;

    public void setQueueListener(Runnable listener) { this.queueListener = listener; }

    private void notifyQueueChanged() { if (queueListener != null) queueListener.run(); }

    public void addToQueue(List<MusicItem> items, String username) {
        if (!crossfading) cancelNext();
        for (MusicItem m : items) {
            if (m != null && !m.isFolder()) queue.add(new QueuedSong(m, username));
        }
        notifyQueueChanged();
        saveState();
        if (getCurrentSong() == null) playNext();
    }

    public List<MusicItem> getQueue() {
        List<MusicItem> copy = new ArrayList<>();
        for (QueuedSong q : queue) copy.add(q.item);
        return copy;
    }

    public void removeFromQueue(int position) {
        if (!crossfading) cancelNext();
        if (position < 0 || position >= queue.size()) return;
        queue.remove(position);
        saveState();
    }

    public void moveInQueue(int from, int to) {
        if (!crossfading) cancelNext();
        if (from < 0 || to < 0 || from >= queue.size() || to >= queue.size()) return;
        queue.add(to, queue.remove(from));
        saveState();
    }

    public String currentStreamUser() {
        return (currentQueued != null && currentQueued.username != null) ? currentQueued.username : currentUsername;
    }

    private static final long SLEEP_FADE_MS = 5000;
    private final Handler sleepHandler = new Handler(Looper.getMainLooper());
    private long sleepEndAt = 0;
    private boolean sleepAtEndOfSong = false;
    private boolean sleepFading = false;
    private Runnable sleepTimerListener;

    public void setSleepTimerListener(Runnable l) { this.sleepTimerListener = l; }
    private void notifySleepTimerChanged() { if (sleepTimerListener != null) sleepTimerListener.run(); }

    private final Runnable sleepFadeStep = new Runnable() {
        @Override
        public void run() {
            long remaining = sleepEndAt - SystemClock.elapsedRealtime();
            if (remaining <= 0) { finishSleepTimer(); return; }
            setPlayerVolume(Math.min(1f, remaining / (float) SLEEP_FADE_MS));
            sleepHandler.postDelayed(this, 100);
        }
    };

    private final Runnable sleepFadeStart = () -> {
        sleepFading = true;
        sleepHandler.post(sleepFadeStep);
    };

    public void setSleepTimer(int minutes) {
        cancelSleepTimerInternal();
        long durationMs = minutes * 60_000L;
        sleepEndAt = SystemClock.elapsedRealtime() + durationMs;
        sleepHandler.postDelayed(sleepFadeStart, Math.max(0, durationMs - SLEEP_FADE_MS));
        notifySleepTimerChanged();
    }

    public void setSleepAtEndOfSong() {
        cancelSleepTimerInternal();
        sleepAtEndOfSong = true;
        notifySleepTimerChanged();
    }

    public void cancelSleepTimer() {
        cancelSleepTimerInternal();
        notifySleepTimerChanged();
    }

    private void cancelSleepTimerInternal() {
        sleepHandler.removeCallbacks(sleepFadeStart);
        sleepHandler.removeCallbacks(sleepFadeStep);
        if (sleepFading) { sleepFading = false; setPlayerVolume(1f); }
        sleepEndAt = 0;
        sleepAtEndOfSong = false;
    }

    private void finishSleepTimer() {
        sleepFading = false;
        sleepEndAt = 0;
        sleepAtEndOfSong = false;
        pauseMusic();
        setPlayerVolume(1f);
        notifySleepTimerChanged();
    }

    private void setPlayerVolume(float v) {
        try { if (mediaPlayer != null) mediaPlayer.setVolume(v, v); } catch (Exception ignored) {}
    }

    public boolean isSleepTimerActive() { return sleepEndAt > 0 || sleepAtEndOfSong; }
    public boolean isSleepAtEndOfSong() { return sleepAtEndOfSong; }
    public long getSleepRemainingMs() {
        return sleepEndAt > 0 ? Math.max(0, sleepEndAt - SystemClock.elapsedRealtime()) : 0;
    }
    private static final int CROSSFADE_PRELOAD_MS = 10_000;
    private final Handler crossfadeHandler = new Handler(Looper.getMainLooper());
    private MediaPlayer nextPlayer = null;
    private MusicItem nextItem = null;
    private int nextIndex = -1;
    private QueuedSong nextQueued = null;
    private boolean nextPrepared = false;
    private boolean crossfading = false;
    private long crossfadeStartAt = 0;
    private int crossfadeMs = 0;
    private int audioSessionId = 0;

    public int getAudioSessionId() { return audioSessionId; }

    private int getCrossfadeSeconds() {
        return getSharedPreferences("ResoNodePrefs", MODE_PRIVATE).getInt("crossfade_seconds", 0);
    }

    private void setVolumeSafe(MediaPlayer mp, float v) {
        try { if (mp != null) mp.setVolume(v, v); } catch (Exception ignored) {}
    }

    private final Runnable crossfadeMonitor = new Runnable() {
        @Override
        public void run() {
            try { checkCrossfade(); } catch (Exception ignored) {}
            crossfadeHandler.postDelayed(this, crossfading ? 50 : 250);
        }
    };

    private void checkCrossfade() {
        if (crossfading) { stepCrossfade(); return; }
        if (mediaPlayer == null || !mediaPlayer.isPlaying()) return;

        int fadeMs = getCrossfadeSeconds() * 1000;
        if (fadeMs <= 0 || isRepeatOne || sleepAtEndOfSong || sleepFading) {
            if (nextPlayer != null) cancelNext();
            return;
        }

        int dur = mediaPlayer.getDuration();
        int pos = mediaPlayer.getCurrentPosition();
        if (dur <= 0 || dur < fadeMs * 2 + 5000) return;

        int remaining = dur - pos;
        if (nextPlayer == null && remaining <= fadeMs + CROSSFADE_PRELOAD_MS) prepareNextPlayer();
        if (nextPlayer != null && nextPrepared && remaining <= fadeMs) startCrossfade(fadeMs);
    }

    private boolean pickNext() {
        nextQueued = null; nextIndex = -1; nextItem = null;
        if (!queue.isEmpty()) {
            nextQueued = queue.get(0);
            nextItem = nextQueued.item;
            return true;
        }
        if (playlist.isEmpty()) return false;
        int idx = currentIndex;
        for (int tries = 0; tries < playlist.size(); tries++) {
            if (isShuffle) {
                idx = new java.util.Random().nextInt(playlist.size());
                if (idx == currentIndex && playlist.size() > 1) idx = (idx + 1) % playlist.size();
            } else {
                idx = (idx + 1) % playlist.size();
            }
            if (!playlist.get(idx).isFolder()) {
                nextIndex = idx;
                nextItem = playlist.get(idx);
                return true;
            }
        }
        return false;
    }

    private void prepareNextPlayer() {
        cancelNext();
        if (!pickNext()) return;
        try {
            String path = nextItem.getPath();
            String url;
            boolean isLocal;
            if (path.startsWith("/") || path.startsWith("content://")) {
                url = path;
                isLocal = true;
            } else if (!NetworkReceiver.isConnected(getApplicationContext())) {
                String localPath = findLocalPath(nextItem);
                if (localPath == null) { cancelNext(); return; }
                url = localPath;
                isLocal = true;
            } else {
                String user = (nextQueued != null && nextQueued.username != null) ? nextQueued.username : currentUsername;
                url = Config.SERVER_URL + "/stream?username=" + user + "&path=" + URLEncoder.encode(path, "UTF-8");
                isLocal = false;
            }

            MediaPlayer mp = new MediaPlayer();
            mp.setWakeMode(getApplicationContext(), PowerManager.PARTIAL_WAKE_LOCK);
            mp.setAudioStreamType(AudioManager.STREAM_MUSIC);
            if (audioSessionId != 0) mp.setAudioSessionId(audioSessionId);

            if (url.startsWith("content://")) {
                mp.setDataSource(getApplicationContext(), Uri.parse(url));
            } else if (!isLocal) {
                Map<String, String> headers = new HashMap<>();
                headers.put("x-secret-key", Config.API_SECRET_KEY);
                mp.setDataSource(getApplicationContext(), Uri.parse(url), headers);
            } else {
                mp.setDataSource(url);
            }

            mp.setOnPreparedListener(p -> { if (p == nextPlayer) nextPrepared = true; });
            mp.setOnErrorListener((p, what, extra) -> {
                if (p == nextPlayer && !crossfading) cancelNext();
                return true;
            });

            nextPlayer = mp;
            nextPrepared = false;
            setVolumeSafe(mp, 0f);
            mp.prepareAsync();
        } catch (Exception e) {
            cancelNext();
        }
    }

    private void startCrossfade(int fadeMs) {
        crossfading = true;
        crossfadeMs = fadeMs;
        crossfadeStartAt = SystemClock.elapsedRealtime();
        setVolumeSafe(nextPlayer, 0f);
        nextPlayer.start();
    }

    private void stepCrossfade() {
        float t = (SystemClock.elapsedRealtime() - crossfadeStartAt) / (float) crossfadeMs;
        if (t >= 1f || nextPlayer == null) { finishCrossfade(); return; }
        double a = t * Math.PI / 2;
        setVolumeSafe(mediaPlayer, (float) Math.cos(a));
        setVolumeSafe(nextPlayer, (float) Math.sin(a));
    }

    private void finishCrossfade() {
        if (nextPlayer == null) { crossfading = false; return; }

        flushListening(false);

        MediaPlayer old = mediaPlayer;
        mediaPlayer = nextPlayer;
        nextPlayer = null;
        crossfading = false;
        nextPrepared = false;

        if (nextQueued != null) {
            queue.remove(nextQueued);
            currentQueued = nextQueued;
            notifyQueueChanged();
        } else {
            currentQueued = null;
            currentIndex = nextIndex;
        }
        nextQueued = null; nextIndex = -1; nextItem = null;

        setVolumeSafe(mediaPlayer, 1f);
        attachMainListeners(mediaPlayer);
        try {
            old.setOnCompletionListener(null);
            old.setOnErrorListener(null);
            old.stop();
        } catch (Exception ignored) {}
        try { old.release(); } catch (Exception ignored) {}

        failureCount = 0;
        startListeningClock();
        updateNotification();
        saveState();
        MusicItem now = getCurrentSong();
        if (callback != null && now != null) {
            callback.onSongChanged(now, mediaPlayer.isPlaying());
            callback.onPlaybackStateChanged(mediaPlayer.isPlaying());
        }
    }

    private void cancelNext() {
        if (nextPlayer != null) {
            try {
                nextPlayer.setOnPreparedListener(null);
                nextPlayer.setOnErrorListener(null);
                nextPlayer.release();
            } catch (Exception ignored) {}
        }
        nextPlayer = null;
        nextPrepared = false;
        nextItem = null; nextQueued = null; nextIndex = -1;
        if (crossfading) {
            crossfading = false;
            setVolumeSafe(mediaPlayer, 1f);
        }
    }
    private String tr(int resId, Object... args) {
        Context localized = LocaleHelper.onAttach(getApplicationContext());
        return args.length == 0 ? localized.getString(resId) : localized.getString(resId, args);
    }

    private OkHttpClient createClient() {
        OkHttpClient.Builder builder = new OkHttpClient.Builder()
                .connectTimeout(30, TimeUnit.SECONDS)
                .readTimeout(120, TimeUnit.SECONDS)
                .addInterceptor(new Interceptor() {
                    @Override
                    public Response intercept(Chain chain) throws IOException {
                        Request original = chain.request();
                        Request request = original.newBuilder()
                                .header("x-secret-key", Config.API_SECRET_KEY)
                                .method(original.method(), original.body())
                                .build();
                        return chain.proceed(request);
                    }
                });
        return Tls12SocketFactory.enableTls12OnPreLollipop(builder).build();
    }
    private final OkHttpClient client = createClient();

    private final BroadcastReceiver bluetoothReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String action = intent.getAction();
            if (android.bluetooth.BluetoothDevice.ACTION_ACL_CONNECTED.equals(action)) {
                if (mediaPlayer != null && !mediaPlayer.isPlaying() && currentIndex != -1) {
                    resumeMusic();
                }
            }
            else if (android.bluetooth.BluetoothDevice.ACTION_ACL_DISCONNECTED.equals(action) ||
                    android.media.AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(action)) {
                if (mediaPlayer != null && mediaPlayer.isPlaying()) {
                    pauseMusic();
                }
            }
        }
    };

    public interface OnSongChangedListener {
        void onSongChanged(MusicItem song, boolean isPlaying);
        void onPlaybackStateChanged(boolean isPlaying);
    }

    public class LocalBinder extends Binder {
        MusicService getService() { return MusicService.this; }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);


        offlineDB = new OfflineDB(this);

        createNotificationChannel();
        showPlaceholderNotification();

        initializePlayer();
        AudioFx.attach(this, audioSessionId);
        initializeMediaSession();
        restoreState();
        recoverPendingListen();

        IntentFilter filter = new IntentFilter();
        filter.addAction(android.bluetooth.BluetoothDevice.ACTION_ACL_CONNECTED);
        filter.addAction(android.bluetooth.BluetoothDevice.ACTION_ACL_DISCONNECTED);
        filter.addAction(android.media.AudioManager.ACTION_AUDIO_BECOMING_NOISY);
        registerReceiver(bluetoothReceiver, filter);
    }

    private void showPlaceholderNotification() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Notification notification = new NotificationCompat.Builder(this, CHANNEL_ID)
                        .setContentTitle(tr(R.string.app_name))
                        .setContentText(tr(R.string.notif_service_active))
                        .setSmallIcon(R.drawable.ic_notification)
                        .setPriority(NotificationCompat.PRIORITY_MIN)
                        .build();
                startForeground(NOTIFICATION_ID, notification);
            }
        } catch (Exception e) { e.printStackTrace(); }
    }

    private void initializePlayer() {
        mediaPlayer = new MediaPlayer();
        mediaPlayer.setWakeMode(getApplicationContext(), PowerManager.PARTIAL_WAKE_LOCK);
        mediaPlayer.setAudioStreamType(AudioManager.STREAM_MUSIC);
        audioSessionId = mediaPlayer.getAudioSessionId();
        attachMainListeners(mediaPlayer);
        crossfadeHandler.post(crossfadeMonitor);
    }

    private void attachMainListeners(MediaPlayer player) {
        player.setOnPreparedListener(mp -> {
            failureCount = 0;
            failedSongs = 0;
            setVolumeSafe(mp, 1f);
            if (resumePosition > 0 && resumePosition < mp.getDuration() - 5000) mp.seekTo(resumePosition);
            resumePosition = -1;
            mp.start();
            startListeningClock();

            songStartTime = System.currentTimeMillis();

            updateNotification();
            saveState();
            MusicItem nowPlaying = getCurrentSong();
            if (callback != null && nowPlaying != null) {
                callback.onSongChanged(nowPlaying, true);
                callback.onPlaybackStateChanged(true);
            }
        });

        player.setOnCompletionListener(mp -> {
            if (crossfading) { finishCrossfade(); return; }

            int currentPos = 0;
            int songDurationMs = 0;
            try {
                currentPos = mp.getCurrentPosition();
                songDurationMs = mp.getDuration();
            } catch (Exception e) {}

            boolean reallyFinished = (songDurationMs <= 0) || (currentPos >= songDurationMs - 5000);

            if (!reallyFinished) {
                android.util.Log.w("MusicService", "Tall de xarxa detectat. Reintentant...");
                handlePlaybackError();
                return;
            }

            MusicItem currentItem = getCurrentSong();
            flushListening(false);

            failureCount = 0;

            if (sleepAtEndOfSong) {
                sleepAtEndOfSong = false;
                updateNotification();
                if (callback != null) callback.onPlaybackStateChanged(false);
                notifySleepTimerChanged();
                return;
            }

            if (isRepeatOne) {
                if (currentItem != null) playInternal(currentItem);
                else playNext();
            } else {
                playNext();
            }
        });

        player.setOnErrorListener((mp, what, extra) -> {
            handlePlaybackError();
            return true;
        });
    }

    private void handlePlaybackError() {
        if (gaveUp) return;
        if (crossfading) { finishCrossfade(); return; }
        stopListeningClock();
        failureCount++;
        if (failureCount < MAX_RETRIES) {
            new Handler(Looper.getMainLooper()).postDelayed(() -> {
                MusicItem retry = getCurrentSong();
                if (retry != null) playInternal(retry);
            }, 1500);
        } else {
            failureCount = 0;
            failedSongs++;
            if (failedSongs >= MAX_FAILED_SONGS) {
                giveUpPlayback(R.string.error_play_failed);
                return;
            }
            new Handler(Looper.getMainLooper()).post(() -> {
                Toast.makeText(getApplicationContext(), tr(R.string.error_play_failed), Toast.LENGTH_SHORT).show();
                playNext();
            });
            if (callback != null) callback.onPlaybackStateChanged(false);
        }
    }

    private void initializeMediaSession() {
        mediaSession = new MediaSessionCompat(this, "MusicService");
        mediaSession.setFlags(MediaSessionCompat.FLAG_HANDLES_MEDIA_BUTTONS | MediaSessionCompat.FLAG_HANDLES_TRANSPORT_CONTROLS);

        mediaSession.setCallback(new MediaSessionCompat.Callback() {
            @Override public void onPlay() { super.onPlay(); resumeMusic(); }
            @Override public void onPause() { super.onPause(); pauseMusic(); }
            @Override public void onSkipToNext() { super.onSkipToNext(); playNextByUser(); }
            @Override public void onSkipToPrevious() { super.onSkipToPrevious(); playPrev(); }
            @Override public void onCustomAction(String action, android.os.Bundle extras) {
                if ("ACTION_CLOSE".equals(action)) {
                    startService(new Intent(MusicService.this, MusicService.class).setAction("ACTION_CLOSE"));
                }
            }
            @Override public void onSeekTo(long pos) {
                if (resumePosition >= 0) { resumePosition = (int) pos; return; }
                super.onSeekTo(pos);
                if (mediaPlayer != null) {
                    failureCount = 0;
                    if (crossfading) cancelNext();
                    mediaPlayer.seekTo((int) pos);
                    updateNotification();
                }
            }
            @Override
            public boolean onMediaButtonEvent(Intent mediaButtonEvent) {
                KeyEvent event = mediaButtonEvent.getParcelableExtra(Intent.EXTRA_KEY_EVENT);
                if (event != null && event.getAction() == KeyEvent.ACTION_DOWN) {
                    switch (event.getKeyCode()) {
                        case KeyEvent.KEYCODE_HEADSETHOOK:
                        case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
                            if (mediaPlayer.isPlaying()) pauseMusic(); else resumeMusic();
                            return true;
                        case KeyEvent.KEYCODE_MEDIA_PLAY: resumeMusic(); return true;
                        case KeyEvent.KEYCODE_MEDIA_PAUSE: pauseMusic(); return true;
                        case KeyEvent.KEYCODE_MEDIA_NEXT: playNextByUser(); return true;
                        case KeyEvent.KEYCODE_MEDIA_PREVIOUS: playPrev(); return true;
                    }
                }
                return super.onMediaButtonEvent(mediaButtonEvent);
            }
        });

        Intent mediaButtonIntent = new Intent(Intent.ACTION_MEDIA_BUTTON);
        mediaButtonIntent.setClass(this, MusicService.class);
        PendingIntent pendingIntent = PendingIntent.getService(this, 0, mediaButtonIntent,
                Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_IMMUTABLE : 0);
        mediaSession.setMediaButtonReceiver(pendingIntent);
        mediaSession.setActive(true);
    }

    @Override
    public void onAudioFocusChange(int focusChange) {
        switch (focusChange) {
            case AudioManager.AUDIOFOCUS_LOSS:
                if (isPlaying()) { pauseMusic(); resumeOnFocusGain = false; } break;
            case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT:
            case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK:
                if (isPlaying()) { pauseMusic(); resumeOnFocusGain = true; } break;
            case AudioManager.AUDIOFOCUS_GAIN:
                if (resumeOnFocusGain) { resumeMusic(); resumeOnFocusGain = false; } break;
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        MediaButtonReceiver.handleIntent(mediaSession, intent);
        if (intent != null && intent.getAction() != null) {
            if ("ACTION_NEXT".equals(intent.getAction())) playNextByUser();
            else if ("ACTION_PREV".equals(intent.getAction())) playPrev();
            else if ("ACTION_PLAY_PAUSE".equals(intent.getAction())) {
                if (isPlaying()) pauseMusic(); else resumeMusic();
            } else if ("ACTION_CLOSE".equals(intent.getAction())) {
                if (isPlaying() && currentQueued == null) {
                    getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
                            .putInt("last_position", mediaPlayer.getCurrentPosition()).commit();
                }
                flushListening(true);
                stopForeground(true);
                stopSelf();
                System.exit(0);
            }
        }
        return START_NOT_STICKY;
    }

    public void playUrl(String url, List<MusicItem> list, int index, String username) {
        resumePosition = -1;
        cancelNext();
        flushListening(false);
        this.failureCount = 0;
        this.currentQueued = null;
        this.playlist = new ArrayList<>(list);
        this.currentIndex = index;
        this.currentUsername = username;

        if (currentIndex >= 0 && currentIndex < playlist.size()) {
            playInternal(playlist.get(currentIndex));
        }
    }


    private void playInternal(MusicItem item) {
        gaveUp = false;
        cancelNext();
        try {
            String urlToPlay = "";
            boolean isLocal = false;
            if (item.getPath().startsWith("/") || item.getPath().startsWith("content://")) {
                urlToPlay = item.getPath();
                isLocal = true;
            }
            else {
                boolean hasInternet = NetworkReceiver.isConnected(getApplicationContext());
                String localPath = findLocalPath(item);
                if (!hasInternet) {
                    if (localPath != null) {
                        urlToPlay = localPath;
                        isLocal = true;
                    } else {
                        playNextDownloaded();
                        return;
                    }
                } else {
                    String encodedPath = URLEncoder.encode(item.getPath(), "UTF-8");
                    urlToPlay = Config.SERVER_URL + "/stream?username=" + currentStreamUser() + "&path=" + encodedPath;
                }
            }
            requestAudioFocusAndPlay(urlToPlay, item, isLocal);

        } catch(Exception e){
            handlePlaybackError();
        }
    }

    private void playNextDownloaded() {
        currentQueued = null;
        for (int i = 1; i < playlist.size(); i++) {
            int index = (currentIndex + i) % playlist.size();
            MusicItem candidate = playlist.get(index);
            if (candidate.isFolder()) continue;

            String path = candidate.getPath();
            boolean available = path.startsWith("/") || path.startsWith("content://");
            if (!available) {
                String local = offlineDB.getLocalFileForServerPath(path);
                available = local != null && new File(local).exists();
            }
            if (available) {
                currentIndex = index;
                playInternal(candidate);
                return;
            }
        }
        giveUpPlayback(R.string.toast_not_available_offline);
    }

    public void stopAndForget() {
        gaveUp = true;
        cancelSleepTimerInternal();
        cancelNext();
        stopListeningClock();
        resetListeningClock();
        try {
            mediaPlayer.setOnErrorListener((mp, what, extra) -> true);
            mediaPlayer.reset();
        } catch (Exception ignored) {}
        playlist.clear();
        queue.clear();
        currentQueued = null;
        currentIndex = -1;
        resumePosition = -1;
        audioManager.abandonAudioFocus(this);
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit().clear().commit();
        stopForeground(true);
        stopSelf();
    }

    private void giveUpPlayback(int messageResId) {
        gaveUp = true;
        stopListeningClock();
        try {
            mediaPlayer.setOnErrorListener((mp, what, extra) -> true);
            mediaPlayer.reset();
        } catch (Exception ignored) {}
        failureCount = 0;
        failedSongs = 0;
        resumePosition = 0;
        Toast.makeText(getApplicationContext(), tr(messageResId), Toast.LENGTH_SHORT).show();
        updateNotification();
        MusicItem song = getCurrentSong();
        if (callback != null && song != null) callback.onSongChanged(song, false);
        if (callback != null) callback.onPlaybackStateChanged(false);
    }

    private String findLocalPath(MusicItem item) {
        if (offlineDB == null) return null;
        try {
            String exact = offlineDB.getLocalFileForServerPath(item.getPath());
            if (exact != null && new File(exact).exists()) return exact;

            List<MusicItem> playlists = offlineDB.getOfflinePlaylists();
            for (MusicItem pl : playlists) {
                List<MusicItem> songs = offlineDB.getSongsInPlaylist(pl.getName());
                for (MusicItem s : songs) {

                    boolean sameArtist = item.getArtist() != null && !item.getArtist().isEmpty()
                            && item.getArtist().equals(s.getArtist());
                    if (s.getName().equals(item.getName()) && sameArtist) {
                        File f = new File(s.getPath());
                        if (f.exists()) return s.getPath();
                    }
                }
            }
        } catch (Exception e) {}
        return null;
    }

    private void requestAudioFocusAndPlay(final String url, final MusicItem originalItem, final boolean isLocalFile) {
        stopListeningClock();
        int result = audioManager.requestAudioFocus(this, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN);
        if (result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            try {
                mediaPlayer.reset();

                if (url.startsWith("content://")) {
                    mediaPlayer.setDataSource(getApplicationContext(), Uri.parse(url));
                } else if (!isLocalFile && url.startsWith("http")) {
                    Map<String, String> headers = new HashMap<>();
                    headers.put("x-secret-key", Config.API_SECRET_KEY);
                    mediaPlayer.setDataSource(getApplicationContext(), Uri.parse(url), headers);
                } else {
                    mediaPlayer.setDataSource(url);
                }

                mediaPlayer.setOnErrorListener(new MediaPlayer.OnErrorListener() {
                    @Override
                    public boolean onError(MediaPlayer mp, int what, int extra) {

                        if (!isLocalFile) {
                            String localPath = findLocalPath(originalItem);
                            if (localPath != null) {
                                requestAudioFocusAndPlay(localPath, originalItem, true);
                                return true;
                            }
                        }
                        handlePlaybackError();
                        return true;
                    }
                });

                mediaPlayer.prepareAsync();

            } catch (Exception e) {

                if (!isLocalFile) {
                    String localPath = findLocalPath(originalItem);
                    if (localPath != null) {
                        requestAudioFocusAndPlay(localPath, originalItem, true);
                        return;
                    }
                }
                handlePlaybackError();
            }
        }
    }

    public void resumeMusic() {
        if (resumePosition >= 0 && getCurrentSong() != null) {
            playInternal(getCurrentSong());
            return;
        }
        if (mediaPlayer != null && !mediaPlayer.isPlaying()) {
            if (audioManager.requestAudioFocus(this, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                mediaPlayer.start();
                startListeningClock();
                updateNotification();
                if (callback != null) callback.onPlaybackStateChanged(true);
            }
        }
    }

    public void pauseMusic() {
        if (crossfading) finishCrossfade();
        if (mediaPlayer != null && mediaPlayer.isPlaying()) {
            mediaPlayer.pause();
            stopListeningClock();
            savePendingListen();
            updateNotification();
            saveState();
            if (callback != null) callback.onPlaybackStateChanged(false);
        }
    }

    public void playNextByUser() {
        failureCount = 0;
        playNext();
    }

    public void playNext() {
        resumePosition = -1;
        flushListening(false);
        if (!queue.isEmpty()) {
            currentQueued = queue.remove(0);
            notifyQueueChanged();
            playInternal(currentQueued.item);
            return;
        }
        currentQueued = null;
        if (playlist.isEmpty()) return;

        int nextIndex;

        if (isShuffle) {
            nextIndex = new java.util.Random().nextInt(playlist.size());
            if (nextIndex == currentIndex && playlist.size() > 1) nextIndex = (nextIndex + 1) % playlist.size();

        } else {
            nextIndex = (currentIndex + 1) % playlist.size();
        }

        MusicItem nextItem = playlist.get(nextIndex);

        if (nextItem.isFolder()) {
            currentIndex = nextIndex;
            playNext();
            return;
        }

        currentIndex = nextIndex;
        playInternal(nextItem);
    }

    public void playPrev() {
        resumePosition = -1;
        cancelNext();
        if (crossfading) { finishCrossfade(); return; }
        cancelNext();
        flushListening(false);
        failureCount = 0;
        if (currentQueued != null) {
            currentQueued = null;
            if (currentIndex >= 0 && currentIndex < playlist.size()) playInternal(playlist.get(currentIndex));
            return;
        }
        if (playlist.isEmpty()) return;
        int prevIndex = (currentIndex - 1 + playlist.size()) % playlist.size();
        MusicItem prevItem = playlist.get(prevIndex);

        if (prevItem.isFolder()) {
            currentIndex = prevIndex;
            playPrev();
            return;
        }

        currentIndex = prevIndex;
        playInternal(prevItem);
    }

    private void saveState() {
        if (playlist.isEmpty() || currentIndex == -1) return;
        final int saveIndex = currentIndex;
        final int savePos = currentQueued != null ? 0
                : resumePosition >= 0 ? resumePosition
                : (mediaPlayer != null) ? mediaPlayer.getCurrentPosition() : 0;
        final String saveUser = currentUsername;
        final List<MusicItem> saveList = new ArrayList<>(playlist);
        final List<QueuedSong> saveQueue = new ArrayList<>(queue);

        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
                    SharedPreferences.Editor editor = prefs.edit();
                    editor.putInt("last_index", saveIndex);
                    editor.putInt("last_position", savePos);
                    editor.putString("last_username", saveUser);
                    JSONArray jsonArray = new JSONArray();
                    for (MusicItem item : saveList) {
                        JSONObject obj = new JSONObject();
                        try {
                            obj.put("name", item.getName());
                            obj.put("type", item.getType());
                            obj.put("path", item.getPath());
                            obj.put("artist", item.getArtist());
                            jsonArray.put(obj);
                        } catch (Exception e) {}
                    }
                    editor.putString("last_playlist", jsonArray.toString());
                    JSONArray queueArray = new JSONArray();
                    for (QueuedSong q : saveQueue) {
                        JSONObject obj = new JSONObject();
                        try {
                            obj.put("name", q.item.getName());
                            obj.put("type", q.item.getType());
                            obj.put("path", q.item.getPath());
                            obj.put("artist", q.item.getArtist());
                            obj.put("username", q.username);
                            queueArray.put(obj);
                        } catch (Exception e) {}
                    }
                    editor.putString("last_queue", queueArray.toString());
                    editor.apply();
                } catch (Exception e) {}
            }
        }).start();
    }

    private void restoreState() {
        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        String playlistJson = prefs.getString("last_playlist", null);
        if (playlistJson != null) {
            try {
                JSONArray jsonArray = new JSONArray(playlistJson);
                playlist.clear();
                for (int i = 0; i < jsonArray.length(); i++) {
                    JSONObject obj = jsonArray.getJSONObject(i);
                    playlist.add(new MusicItem(obj.getString("name"), obj.getString("type"), obj.getString("path"), obj.optString("artist", "")));
                }
                currentIndex = prefs.getInt("last_index", 0);
                currentUsername = prefs.getString("last_username", "");
                resumePosition = playlist.isEmpty() ? -1 : prefs.getInt("last_position", 0);
            } catch (Exception e) {}
        }
        String queueJson = prefs.getString("last_queue", null);
        if (queueJson != null) {
            try {
                JSONArray arr = new JSONArray(queueJson);
                queue.clear();
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject obj = arr.getJSONObject(i);
                    MusicItem m = new MusicItem(obj.getString("name"), obj.getString("type"),
                            obj.getString("path"), obj.optString("artist", ""));
                    queue.add(new QueuedSong(m, obj.optString("username", currentUsername)));
                }
            } catch (Exception e) {}
        }
    }

    public boolean isPlaying() { return mediaPlayer != null && mediaPlayer.isPlaying(); }
    public int getCurrentPosition() { return mediaPlayer != null ? mediaPlayer.getCurrentPosition() : 0; }
    public int getDuration() { return mediaPlayer != null ? mediaPlayer.getDuration() : 0; }
    public void seekTo(int pos) {
        if (resumePosition >= 0) { resumePosition = pos; return; }
        if (mediaPlayer != null) {
            failureCount = 0;
            if (crossfading) cancelNext();
            mediaPlayer.seekTo(pos);
        }
    }
    public MusicItem getCurrentSong() {
        if (currentQueued != null) return currentQueued.item;
        return (currentIndex >= 0 && currentIndex < playlist.size()) ? playlist.get(currentIndex) : null;
    }
    public void setCallback(OnSongChangedListener callback) { this.callback = callback; }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(CHANNEL_ID, tr(R.string.channel_player_name), NotificationManager.IMPORTANCE_LOW);
            channel.setSound(null, null);
            getSystemService(NotificationManager.class).createNotificationChannel(channel);
        }
    }

    private void updateNotification() {
        final MusicItem item = getCurrentSong();
        if (item == null) return;

        if (item.getPath().startsWith("/") || item.getPath().startsWith("content://")) {
            byte[] art = readEmbeddedArt(item.getPath());
            if (art != null) {
                Glide.with(this).asBitmap().load(art)
                        .into(new CustomTarget<Bitmap>(512, 512) {
                            @Override
                            public void onResourceReady(@NonNull Bitmap resource, @Nullable Transition<? super Bitmap> transition) {
                                renderNotification(item, resource);
                            }
                            @Override public void onLoadCleared(@Nullable android.graphics.drawable.Drawable placeholder) {}
                        });
                return;
            }
        }

        Object artUrl = null;
        File localCover = null;


        if (item.getPath().startsWith("/")) {

            if (offlineDB != null) {
                String originalPath = offlineDB.getServerPathForLocalFile(item.getPath());
                if (originalPath != null) {
                    artUrl = CoverModel.of(currentStreamUser(), originalPath);
                }

                List<MusicItem> playlists = offlineDB.getOfflinePlaylists();
                for(MusicItem pl : playlists) {
                    List<MusicItem> songs = offlineDB.getSongsInPlaylist(pl.getName());
                    for(MusicItem s : songs) {
                        if (s.getPath().equals(item.getPath())) {
                            File dir = getDir("offline_music", Context.MODE_PRIVATE);
                            localCover = new File(dir, "cover_" + pl.getName().replaceAll("[^a-zA-Z0-9.-]", "_") + ".jpg");
                            break;
                        }
                    }
                    if(localCover != null && localCover.exists()) break;
                }
            }
        } else if (item.getPath().startsWith("content://")) {
            String pl = offlineDB != null ? offlineDB.getPlaylistForLocalSong(item.getPath(), null) : null;
            if (pl != null) {
                artUrl = CoverModel.of(currentUsername, pl);
                localCover = new File(getDir("offline_music", Context.MODE_PRIVATE),
                        "cover_" + pl.replaceAll("[^a-zA-Z0-9.-]", "_") + ".jpg");
            }
        } else {
            artUrl = CoverModel.of(currentStreamUser(), item.getPath());
        }

        final Bitmap defaultIcon = BitmapFactory.decodeResource(getResources(), R.mipmap.ic_launcher);
        final File finalLocalCover = localCover;

        Glide.with(this)
                .asBitmap()
                .load(artUrl)
                .error(Glide.with(this).asBitmap().load(finalLocalCover))
                .placeholder(R.mipmap.ic_launcher)
                .into(new CustomTarget<Bitmap>(512, 512) {
                    @Override
                    public void onResourceReady(@NonNull Bitmap resource, @Nullable Transition<? super Bitmap> transition) {
                        renderNotification(item, resource);
                    }
                    @Override public void onLoadCleared(@Nullable android.graphics.drawable.Drawable placeholder) {}
                    @Override
                    public void onLoadFailed(@Nullable android.graphics.drawable.Drawable errorDrawable) {
                        renderNotification(item, defaultIcon);
                    }
                });
    }

    private void renderNotification(MusicItem item, Bitmap largeIcon) {
        if (item == null || mediaPlayer == null) return;

        String cleanTitle = item.getName()
                .replace(".mp3", "").replace(".MP3", "")
                .replaceAll("^(\\d+[\\s_\\-]*)+", "");

        String artistName = item.getArtist();
        if (artistName == null || artistName.isEmpty()) artistName = tr(R.string.artist_resonode_music);

        Intent openAppIntent = new Intent(this, MainActivity.class);
        openAppIntent.setFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent contentIntent = PendingIntent.getActivity(this, 0, openAppIntent,
                Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_IMMUTABLE : 0);

        Intent prevI = new Intent(this, MusicService.class).setAction("ACTION_PREV");
        PendingIntent pPrev = PendingIntent.getService(this, 1, prevI, Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_IMMUTABLE : 0);

        Intent playI = new Intent(this, MusicService.class).setAction("ACTION_PLAY_PAUSE");
        PendingIntent pPlay = PendingIntent.getService(this, 2, playI, Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_IMMUTABLE : 0);

        Intent nextI = new Intent(this, MusicService.class).setAction("ACTION_NEXT");
        PendingIntent pNext = PendingIntent.getService(this, 3, nextI, Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_IMMUTABLE : 0);

        Intent closeI = new Intent(this, MusicService.class).setAction("ACTION_CLOSE");
        PendingIntent pClose = PendingIntent.getService(this, 4, closeI, Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_IMMUTABLE : 0);

        int playIcon = mediaPlayer.isPlaying() ? android.R.drawable.ic_media_pause : android.R.drawable.ic_media_play;

        mediaSession.setMetadata(new MediaMetadataCompat.Builder()
                .putString(MediaMetadataCompat.METADATA_KEY_TITLE, cleanTitle)
                .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, artistName)
                .putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, largeIcon)
                .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, mediaPlayer.getDuration())
                .build());

        mediaSession.setPlaybackState(new PlaybackStateCompat.Builder()
                .setState(mediaPlayer.isPlaying() ? PlaybackStateCompat.STATE_PLAYING : PlaybackStateCompat.STATE_PAUSED, mediaPlayer.getCurrentPosition(), 1f)
                .setActions(PlaybackStateCompat.ACTION_SEEK_TO | PlaybackStateCompat.ACTION_PLAY_PAUSE | PlaybackStateCompat.ACTION_SKIP_TO_NEXT | PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS)
                .addCustomAction("ACTION_CLOSE", tr(R.string.notif_action_close), android.R.drawable.ic_menu_close_clear_cancel)
                .build());

        NotificationCompat.Builder notification = new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(cleanTitle)
                .setContentText(artistName)
                .setLargeIcon(largeIcon)
                .setContentIntent(contentIntent)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setOnlyAlertOnce(true)
                .setStyle(new androidx.media.app.NotificationCompat.MediaStyle()
                        .setMediaSession(mediaSession.getSessionToken())
                        .setShowActionsInCompactView(0, 1, 2))
                .addAction(android.R.drawable.ic_media_previous, tr(R.string.notif_action_prev), pPrev)
                .addAction(playIcon, mediaPlayer.isPlaying() ? tr(R.string.notif_action_pause) : tr(R.string.notif_action_play), pPlay)
                .addAction(android.R.drawable.ic_media_next, tr(R.string.notif_action_next), pNext)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, tr(R.string.notif_action_close), pClose)
                .setOngoing(mediaPlayer.isPlaying());

        startForeground(NOTIFICATION_ID, notification.build());
    }

    @Nullable @Override public IBinder onBind(Intent intent) { return binder; }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        super.onTaskRemoved(rootIntent);
        if (!isPlaying()) {
            stopForeground(true);
            stopSelf();
        }
    }

    @Override public void onDestroy() {
        super.onDestroy();
        flushListening(true);
        sleepHandler.removeCallbacksAndMessages(null);
        crossfadeHandler.removeCallbacksAndMessages(null);
        AudioFx.releaseCurrent();
        cancelNext();
        try { unregisterReceiver(bluetoothReceiver); } catch (Exception e) {}

        saveState();
        if (mediaPlayer != null) { mediaPlayer.release(); mediaPlayer = null; }
        if (mediaSession != null) { mediaSession.release(); }
        if (tempFile != null && tempFile.exists()) { tempFile.delete(); }
    }

    public static void syncHistory(Context context) {
        if (AppPrefs.isLocalMode(context)) return;
        final OfflineDB db = new OfflineDB(context);
        final List<JSONObject> unsynced = db.getUnsyncedPlays();
        if (unsynced.isEmpty()) return;

        new Thread(() -> {
            try {
                SessionManager session = new SessionManager(context);
                if (!session.isWrappedEnabled()) return;

                JSONObject json = new JSONObject();
                json.put("username", session.getUsername());

                JSONArray plays = new JSONArray();
                List<Integer> idsToMark = new ArrayList<>();

                for (JSONObject p : unsynced) {
                    plays.put(p);
                    idsToMark.add(p.getInt("id"));
                }
                json.put("plays", plays);

                OkHttpClient client = new OkHttpClient();
                okhttp3.RequestBody body = okhttp3.RequestBody.create(
                        okhttp3.MediaType.parse("application/json; charset=utf-8"),
                        json.toString()
                );

                Request request = new Request.Builder()
                        .url(Config.SERVER_URL + "/stats/sync")
                        .header("x-secret-key", Config.API_SECRET_KEY)
                        .post(body)
                        .build();

                try (Response response = client.newCall(request).execute()) {
                    if (response.isSuccessful()) {
                        db.markAsSynced(idsToMark);
                    }
                }

            } catch (Exception e) { e.printStackTrace(); }
        }).start();
    }

    private boolean isShuffle = false;

    public void toggleShuffle() {
        if (!crossfading) cancelNext();
        this.isShuffle = !this.isShuffle;
    }

    public boolean isShuffleEnabled() {
        return isShuffle;
    }

    private byte[] readEmbeddedArt(String path) {
        android.media.MediaMetadataRetriever mmr = new android.media.MediaMetadataRetriever();
        try {
            if (path.startsWith("content://")) mmr.setDataSource(this, Uri.parse(path));
            else mmr.setDataSource(path);
            return mmr.getEmbeddedPicture();
        } catch (Exception e) {
            return null;
        } finally {
            try { mmr.release(); } catch (Exception ignored) {}
        }
    }
}