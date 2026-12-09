package dev.adrialemany.resonode;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.Toolbar;

import com.google.android.material.switchmaterial.SwitchMaterial;

import java.util.ArrayList;
import java.util.List;

public class EqualizerActivity extends AppCompatActivity {

    private static final int ACCENT = 0xFFF2B327;
    private static final int[] PRESET_NAMES = {
            R.string.eq_preset_flat, R.string.eq_preset_bass, R.string.eq_preset_treble,
            R.string.eq_preset_vocal, R.string.eq_preset_pop, R.string.eq_preset_rock,
            R.string.eq_preset_electronic, R.string.eq_preset_acoustic, R.string.eq_preset_custom
    };

    @Override
    protected void attachBaseContext(Context newBase) {
        super.attachBaseContext(LocaleHelper.onAttach(newBase));
    }

    private SharedPreferences prefs;
    private AudioFx.BandInfo info;
    private SwitchMaterial swEnabled, swNormalize;
    private Spinner spPreset;
    private SeekBar sbBass;
    private TextView tvBass;
    private View eqControls;
    private final List<SeekBar> bandBars = new ArrayList<>();
    private final List<TextView> bandValues = new ArrayList<>();
    private boolean updating = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_equalizer);
        prefs = getSharedPreferences(AudioFx.PREFS, MODE_PRIVATE);

        boolean pureBlack = prefs.getBoolean("pure_black", false);
        int bg = pureBlack ? 0xFF000000 : 0xFF121212;
        int barColor = pureBlack ? 0xFF000000 : 0xFF191414;
        getWindow().getDecorView().setBackgroundColor(bg);
        findViewById(R.id.eq_root).setBackgroundColor(bg);

        Toolbar toolbar = findViewById(R.id.toolbar_eq);
        toolbar.setBackgroundColor(barColor);
        setSupportActionBar(toolbar);
        if (getSupportActionBar() != null) {
            getSupportActionBar().setDisplayHomeAsUpEnabled(true);
            getSupportActionBar().setTitle(getString(R.string.eq_title));
        }

        swEnabled = findViewById(R.id.sw_eq_enabled);
        swNormalize = findViewById(R.id.sw_eq_normalize);
        spPreset = findViewById(R.id.sp_eq_preset);
        sbBass = findViewById(R.id.sb_eq_bass);
        tvBass = findViewById(R.id.tv_eq_bass);
        eqControls = findViewById(R.id.ll_eq_controls);

        info = AudioFx.readBands(this);
        if (info == null) {
            findViewById(R.id.tv_eq_unsupported).setVisibility(View.VISIBLE);
            eqControls.setVisibility(View.GONE);
            swEnabled.setVisibility(View.GONE);
        } else {
            buildBands();
        }

        setupPresetSpinner();
        setupBass();
        setupSwitches();
        findViewById(R.id.btn_eq_reset).setOnClickListener(v -> resetAll());
        refreshAll();
    }

    @Override
    public boolean onSupportNavigateUp() {
        finish();
        return true;
    }


    private void buildBands() {
        LinearLayout container = findViewById(R.id.ll_eq_bands);
        container.removeAllViews();
        bandBars.clear();
        bandValues.clear();
        float d = getResources().getDisplayMetrics().density;
        int barLength = (int) (200 * d);

        for (int i = 0; i < info.count(); i++) {
            final int band = i;

            LinearLayout col = new LinearLayout(this);
            col.setOrientation(LinearLayout.VERTICAL);
            col.setGravity(Gravity.CENTER_HORIZONTAL);
            col.setClipChildren(false);
            col.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

            TextView value = new TextView(this);
            value.setTextColor(0xFFAAAAAA);
            value.setTextSize(11);
            value.setGravity(Gravity.CENTER);
            col.addView(value);

            FrameLayout frame = new FrameLayout(this);
            frame.setClipChildren(false);
            LinearLayout.LayoutParams fp = new LinearLayout.LayoutParams((int) (48 * d), barLength);
            fp.topMargin = (int) (8 * d);
            fp.bottomMargin = (int) (8 * d);
            frame.setLayoutParams(fp);

            SeekBar sb = new SeekBar(this);
            sb.setLayoutParams(new FrameLayout.LayoutParams(barLength, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
            sb.setRotation(270f);
            sb.setMax(info.maxLevel - info.minLevel);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                sb.setProgressTintList(ColorStateList.valueOf(ACCENT));
                sb.setThumbTintList(ColorStateList.valueOf(ACCENT));
            }
            sb.setOnTouchListener((v, e) -> {
                if (e.getActionMasked() == MotionEvent.ACTION_DOWN) v.getParent().requestDisallowInterceptTouchEvent(true);
                return false;
            });
            sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                @Override public void onProgressChanged(SeekBar s, int p, boolean fromUser) {
                    showBandValue(band);
                    if (fromUser && !updating) onBandChangedByUser();
                }
                @Override public void onStartTrackingTouch(SeekBar s) {}
                @Override public void onStopTrackingTouch(SeekBar s) {}
            });
            frame.addView(sb);
            col.addView(frame);

            TextView hz = new TextView(this);
            hz.setTextColor(0xFFFFFFFF);
            hz.setTextSize(11);
            hz.setGravity(Gravity.CENTER);
            int f = info.centerHz[i];
            hz.setText(f < 1000 ? getString(R.string.eq_hz, f) : getString(R.string.eq_khz, f / 1000f));
            col.addView(hz);

            container.addView(col);
            bandBars.add(sb);
            bandValues.add(value);
        }
    }

    private void showBandValue(int band) {
        int level = info.minLevel + bandBars.get(band).getProgress();
        bandValues.get(band).setText(getString(R.string.eq_db, level / 100f));
    }

    private short[] currentBarLevels() {
        short[] levels = new short[bandBars.size()];
        for (int i = 0; i < levels.length; i++) levels[i] = (short) (info.minLevel + bandBars.get(i).getProgress());
        return levels;
    }

    private void setBars(short[] levels) {
        updating = true;
        for (int i = 0; i < bandBars.size() && i < levels.length; i++) {
            bandBars.get(i).setProgress(levels[i] - info.minLevel);
            showBandValue(i);
        }
        updating = false;
    }

    private void onBandChangedByUser() {
        AudioFx.saveCustom(this, currentBarLevels());
        updating = true;
        spPreset.setSelection(AudioFx.PRESET_KEYS.length - 1);
        updating = false;
        AudioFx.applyCurrent();
    }


    private void setupPresetSpinner() {
        String[] names = new String[PRESET_NAMES.length];
        for (int i = 0; i < names.length; i++) names[i] = getString(PRESET_NAMES[i]);
        ArrayAdapter<String> adapter = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, names);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spPreset.setAdapter(adapter);

        spPreset.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int pos, long id) {
                if (view instanceof TextView) ((TextView) view).setTextColor(0xFFFFFFFF);
                if (updating || info == null) return;
                prefs.edit().putString(AudioFx.KEY_PRESET, AudioFx.PRESET_KEYS[pos]).apply();
                setBars(AudioFx.levelsFor(EqualizerActivity.this, info));
                AudioFx.applyCurrent();
            }
            @Override public void onNothingSelected(AdapterView<?> parent) {}
        });
    }

    private void setupBass() {
        sbBass.setMax(100);
        sbBass.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean fromUser) {
                tvBass.setText(getString(R.string.eq_percent, p));
                if (fromUser && !updating) {
                    prefs.edit().putInt(AudioFx.KEY_BASS, p * 10).apply();
                    AudioFx.applyCurrent();
                }
            }
            @Override public void onStartTrackingTouch(SeekBar s) {}
            @Override public void onStopTrackingTouch(SeekBar s) {}
        });
        if (!AudioFx.isBassSupported()) findViewById(R.id.ll_eq_bass_section).setVisibility(View.GONE);
    }

    private void setupSwitches() {
        swEnabled.setOnCheckedChangeListener((b, on) -> {
            if (updating) return;
            prefs.edit().putBoolean(AudioFx.KEY_ENABLED, on).apply();
            setControlsEnabled(on);
            AudioFx.applyCurrent();
        });

        if (AudioFx.isNormalizeSupported()) {
            swNormalize.setOnCheckedChangeListener((b, on) -> {
                if (updating) return;
                prefs.edit().putBoolean(AudioFx.KEY_NORMALIZE, on).apply();
                AudioFx.applyCurrent();
            });
        } else {
            findViewById(R.id.ll_eq_normalize_section).setVisibility(View.GONE);
        }
    }

    private void setControlsEnabled(boolean on) {
        eqControls.setAlpha(on ? 1f : 0.4f);
        spPreset.setEnabled(on);
        sbBass.setEnabled(on);
        for (SeekBar sb : bandBars) sb.setEnabled(on);
    }

    private void refreshAll() {
        updating = true;
        boolean on = prefs.getBoolean(AudioFx.KEY_ENABLED, false);
        swEnabled.setChecked(on);
        swNormalize.setChecked(prefs.getBoolean(AudioFx.KEY_NORMALIZE, false));

        String preset = prefs.getString(AudioFx.KEY_PRESET, "flat");
        for (int i = 0; i < AudioFx.PRESET_KEYS.length; i++) {
            if (AudioFx.PRESET_KEYS[i].equals(preset)) spPreset.setSelection(i);
        }

        int bass = prefs.getInt(AudioFx.KEY_BASS, 0) / 10;
        sbBass.setProgress(bass);
        tvBass.setText(getString(R.string.eq_percent, bass));
        updating = false;

        if (info != null) setBars(AudioFx.levelsFor(this, info));
        setControlsEnabled(on);
    }

    private void resetAll() {
        prefs.edit()
                .putString(AudioFx.KEY_PRESET, "flat")
                .putInt(AudioFx.KEY_BASS, 0)
                .putBoolean(AudioFx.KEY_NORMALIZE, false)
                .remove(AudioFx.KEY_CUSTOM)
                .apply();
        refreshAll();
        AudioFx.applyCurrent();
    }
}