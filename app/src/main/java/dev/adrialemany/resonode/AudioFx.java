package dev.adrialemany.resonode;

import android.content.Context;
import android.content.SharedPreferences;
import android.media.MediaPlayer;
import android.media.audiofx.AudioEffect;
import android.media.audiofx.BassBoost;
import android.media.audiofx.DynamicsProcessing;
import android.media.audiofx.Equalizer;
import android.os.Build;

import androidx.annotation.RequiresApi;

public final class AudioFx {

    public static final String PREFS = "ResoNodePrefs";
    public static final String KEY_ENABLED = "eq_enabled";
    public static final String KEY_PRESET = "eq_preset";
    public static final String KEY_CUSTOM = "eq_custom";
    public static final String KEY_BASS = "eq_bass";
    public static final String KEY_NORMALIZE = "eq_normalize";

    public static final String[] PRESET_KEYS = {"flat", "bass", "treble", "vocal", "pop", "rock", "electronic", "acoustic", "custom"};
    public static final String PRESET_CUSTOM = "custom";

    private static final float[] REF_HZ = {60f, 230f, 910f, 3600f, 14000f};
    private static final float[][] PRESET_DB = {
            {0, 0, 0, 0, 0},
            {6, 4, 0, 0, 0},
            {0, 0, 0, 4, 6},
            {-2, 0, 3, 4, 1},
            {-1, 2, 4, 2, -1},
            {5, 3, -1, 3, 5},
            {6, 4, 0, 2, 5},
            {3, 1, 1, 3, 3},
    };

    public static class BandInfo {
        public final int[] centerHz;
        public final short minLevel, maxLevel;
        BandInfo(int[] centerHz, short minLevel, short maxLevel) {
            this.centerHz = centerHz; this.minLevel = minLevel; this.maxLevel = maxLevel;
        }
        public int count() { return centerHz.length; }
    }

    private static AudioFx current;

    private final Context app;
    private Equalizer eq;
    private BassBoost bass;
    private AudioEffect normalizer;

    private AudioFx(Context ctx, int sessionId) {
        app = ctx.getApplicationContext();
        try { eq = new Equalizer(0, sessionId); } catch (Exception e) { eq = null; }
        try { bass = new BassBoost(0, sessionId); } catch (Exception e) { bass = null; }
        if (isNormalizeSupported()) normalizer = createNormalizer(sessionId);
    }


    public static void attach(Context ctx, int sessionId) {
        releaseCurrent();
        if (sessionId == 0) return;
        current = new AudioFx(ctx, sessionId);
        current.apply();
    }

    public static void releaseCurrent() {
        if (current == null) return;
        try { if (current.eq != null) current.eq.release(); } catch (Exception ignored) {}
        try { if (current.bass != null) current.bass.release(); } catch (Exception ignored) {}
        try { if (current.normalizer != null) current.normalizer.release(); } catch (Exception ignored) {}
        current = null;
    }

    public static void applyCurrent() {
        if (current != null) current.apply();
    }

    private void apply() {
        SharedPreferences p = prefs(app);
        boolean enabled = p.getBoolean(KEY_ENABLED, false);

        if (eq != null) {
            try {
                if (enabled) {
                    short[] levels = levelsFor(app, infoOf(eq));
                    for (short i = 0; i < levels.length; i++) eq.setBandLevel(i, levels[i]);
                }
                eq.setEnabled(enabled);
            } catch (Exception ignored) {}
        }
        if (bass != null) {
            try {
                int strength = p.getInt(KEY_BASS, 0);
                if (bass.getStrengthSupported()) bass.setStrength((short) strength);
                bass.setEnabled(enabled && strength > 0);
            } catch (Exception ignored) {}
        }
        if (normalizer != null) {
            try { normalizer.setEnabled(p.getBoolean(KEY_NORMALIZE, false)); } catch (Exception ignored) {}
        }
    }

    @RequiresApi(Build.VERSION_CODES.P)
    private static AudioEffect createNormalizer(int sessionId) {
        try {
            DynamicsProcessing.Config cfg = new DynamicsProcessing.Config.Builder(
                    DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION, 2,
                    false, 0,
                    true, 1,
                    false, 0,
                    true)
                    .build();
            // Por encima de -24 dB comprime 3:1; luego sube 6 dB para compensar
            cfg.setMbcBandAllChannelsTo(0, new DynamicsProcessing.MbcBand(
                    true, 20000f, 5f, 200f, 3f, -24f, 6f, -90f, 1f, 0f, 6f));
            // Nunca por encima de -1 dB
            cfg.setLimiterAllChannelsTo(new DynamicsProcessing.Limiter(
                    true, true, 0, 1f, 60f, 10f, -1f, 0f));
            return new DynamicsProcessing(0, sessionId, cfg);
        } catch (Exception e) {
            return null;
        }
    }


    public static boolean isNormalizeSupported() {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.P;
    }

    public static boolean isBassSupported() {
        try {
            return current == null || (current.bass != null && current.bass.getStrengthSupported());
        } catch (Exception e) {
            return false;
        }
    }

    public static BandInfo readBands(Context ctx) {
        if (current != null && current.eq != null) {
            try { return infoOf(current.eq); } catch (Exception ignored) {}
        }
        MediaPlayer tmp = null;
        Equalizer e = null;
        try {
            tmp = new MediaPlayer();
            e = new Equalizer(0, tmp.getAudioSessionId());
            return infoOf(e);
        } catch (Exception ex) {
            return null;
        } finally {
            if (e != null) try { e.release(); } catch (Exception ignored) {}
            if (tmp != null) tmp.release();
        }
    }

    private static BandInfo infoOf(Equalizer e) {
        short n = e.getNumberOfBands();
        short[] range = e.getBandLevelRange();
        int[] hz = new int[n];
        for (short i = 0; i < n; i++) hz[i] = e.getCenterFreq(i) / 1000;
        return new BandInfo(hz, range[0], range[1]);
    }

    public static short[] levelsFor(Context ctx, BandInfo info) {
        SharedPreferences p = prefs(ctx);
        String preset = p.getString(KEY_PRESET, "flat");
        if (PRESET_CUSTOM.equals(preset)) {
            short[] custom = parseCustom(p.getString(KEY_CUSTOM, null), info.count());
            if (custom != null) return clamp(custom, info);
            preset = "flat";
        }
        return presetLevels(preset, info);
    }

    public static short[] presetLevels(String preset, BandInfo info) {
        int idx = 0;
        for (int i = 0; i < PRESET_DB.length; i++) if (PRESET_KEYS[i].equals(preset)) idx = i;
        short[] out = new short[info.count()];
        for (int b = 0; b < out.length; b++) {
            out[b] = (short) Math.round(interpolate(PRESET_DB[idx], info.centerHz[b]) * 100);
        }
        return clamp(out, info);
    }

    public static void saveCustom(Context ctx, short[] levels) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < levels.length; i++) {
            if (i > 0) sb.append(',');
            sb.append(levels[i]);
        }
        prefs(ctx).edit()
                .putString(KEY_CUSTOM, sb.toString())
                .putString(KEY_PRESET, PRESET_CUSTOM)
                .apply();
    }

    private static float interpolate(float[] db, float hz) {
        if (hz <= REF_HZ[0]) return db[0];
        if (hz >= REF_HZ[REF_HZ.length - 1]) return db[db.length - 1];
        for (int i = 0; i < REF_HZ.length - 1; i++) {
            if (hz <= REF_HZ[i + 1]) {
                double t = (Math.log(hz) - Math.log(REF_HZ[i])) / (Math.log(REF_HZ[i + 1]) - Math.log(REF_HZ[i]));
                return (float) (db[i] + t * (db[i + 1] - db[i]));
            }
        }
        return 0;
    }

    private static short[] clamp(short[] levels, BandInfo info) {
        for (int i = 0; i < levels.length; i++) {
            levels[i] = (short) Math.max(info.minLevel, Math.min(info.maxLevel, levels[i]));
        }
        return levels;
    }

    private static short[] parseCustom(String csv, int n) {
        if (csv == null) return null;
        String[] parts = csv.split(",");
        if (parts.length != n) return null;
        try {
            short[] out = new short[n];
            for (int i = 0; i < n; i++) out[i] = Short.parseShort(parts[i].trim());
            return out;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static SharedPreferences prefs(Context c) {
        return c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}