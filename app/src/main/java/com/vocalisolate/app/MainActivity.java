package com.vocalisolate.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.Locale;

public final class MainActivity extends Activity {
    private static final int PICK_AUDIO = 1;
    private static final int SAVE_WAV = 2;
    private static final int BACKGROUND = 0xff111016;
    private static final int SURFACE = 0xff1d1b25;
    private static final int BORDER = 0xff353140;
    private static final int TEXT = 0xfff5efff;
    private static final int SUBTLE = 0xffbeb5cb;
    private static final int ACCENT = 0xffd3bcff;
    private static final int ACCENT_INK = 0xff241338;
    private static final int ERROR = 0xffffb4ac;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable refresh = new Runnable() {
        @Override
        public void run() {
            updateState();
            updatePlayback();
            handler.postDelayed(this, 250);
        }
    };

    private Uri selectedSong;
    private String selectedName;
    private SeparationService.State displayed;
    private SeparationService.State startingFrom;
    private SeparationService.State selectedAt;
    private LinearLayout jobPanel;
    private LinearLayout resultPanel;
    private Button choose;
    private Button youtube;
    private Button start;
    private Button cancel;
    private Button play;
    private Button save;
    private TextView jobTitle;
    private TextView jobPercent;
    private TextView jobDetail;
    private TextView sourceName;
    private TextView resultName;
    private TextView playbackTime;
    private ProgressBar conversionProgress;
    private SeekBar seek;
    private MediaPlayer player;
    private boolean playerReady;
    private boolean saving;
    private boolean scrubbing;

    @Override
    public void onCreate(Bundle saved) {
        super.onCreate(saved);
        if (saved != null) {
            String uri = saved.getString("song_uri");
            if (uri != null) {
                selectedSong = Uri.parse(uri);
                selectedName = saved.getString("song_name");
            }
        }
        buildScreen();
        render();
    }

    @Override
    protected void onStart() {
        super.onStart();
        handler.post(refresh);
    }

    @Override
    protected void onStop() {
        super.onStop();
        handler.removeCallbacks(refresh);
        resetPlayer();
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        if (selectedSong != null) {
            out.putString("song_uri", selectedSong.toString());
            out.putString("song_name", selectedName);
        }
    }

    private void buildScreen() {
        if (Build.VERSION.SDK_INT >= 30) {
            getWindow().setDecorFitsSystemWindows(false);
        } else {
            getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        }
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(BACKGROUND);
        scroll.setClipToPadding(false);
        scroll.setOnApplyWindowInsetsListener((view, insets) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                Insets bars = insets.getInsets(WindowInsets.Type.systemBars()
                        | WindowInsets.Type.displayCutout());
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            } else {
                view.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                        insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            }
            return insets;
        });

        FrameLayout page = new FrameLayout(this);
        LinearLayout content = column();
        content.setPadding(dp(24), dp(30), dp(24), dp(28));
        int available = getResources().getDisplayMetrics().widthPixels;
        FrameLayout.LayoutParams width = new FrameLayout.LayoutParams(
                Math.min(available, dp(540)), FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        page.addView(content, width);
        scroll.addView(page, new ScrollView.LayoutParams(-1, -2));
        setContentView(scroll);

        ImageView emblem = new ImageView(this);
        emblem.setImageResource(R.drawable.ic_launcher);
        emblem.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        content.addView(emblem, new LinearLayout.LayoutParams(dp(64), dp(64)));
        TextView title = label("Vocal Isolate", 36, TEXT, true);
        title.setLetterSpacing(-0.035f);
        if (Build.VERSION.SDK_INT >= 28) {
            title.setAccessibilityHeading(true);
        }
        add(content, title, 12);
        add(content, label("Extract the vocals from a song.", 17, SUBTLE, false), 5);

        LinearLayout source = panel();
        add(content, source, 27);
        add(source, label("Song", 17, TEXT, true), 0);
        sourceName = label("", 15, SUBTLE, false);
        sourceName.setMaxLines(2);
        sourceName.setEllipsize(TextUtils.TruncateAt.END);
        add(source, sourceName, 4);
        choose = button("Choose audio file", false);
        choose.setOnClickListener(view -> chooseSong());
        youtube = button("Use YouTube link", false);
        youtube.setOnClickListener(view -> chooseYoutubeLink());
        LinearLayout sources = new LinearLayout(this);
        LinearLayout.LayoutParams fileButton = new LinearLayout.LayoutParams(0, -1, 1);
        fileButton.rightMargin = dp(8);
        sources.addView(choose, fileButton);
        sources.addView(youtube, new LinearLayout.LayoutParams(0, -1, 1));
        add(source, sources, 12);

        start = button("Isolate vocals", true);
        start.setOnClickListener(view -> startConversion());
        add(source, start, 10);

        jobPanel = panel();
        add(content, jobPanel, 14);
        LinearLayout jobHeader = new LinearLayout(this);
        jobHeader.setGravity(Gravity.CENTER_VERTICAL);
        add(jobPanel, jobHeader, 0);
        jobTitle = label("", 17, TEXT, true);
        jobTitle.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        jobHeader.addView(jobTitle, new LinearLayout.LayoutParams(0, -2, 1));
        jobPercent = label("", 15, ACCENT, true);
        jobHeader.addView(jobPercent, new LinearLayout.LayoutParams(-2, -2));
        conversionProgress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        conversionProgress.setMax(100);
        conversionProgress.setProgressTintList(ColorStateList.valueOf(ACCENT));
        conversionProgress.setProgressBackgroundTintList(ColorStateList.valueOf(BORDER));
        conversionProgress.setContentDescription("Vocal separation progress");
        add(jobPanel, conversionProgress, 9);
        jobDetail = label("", 15, SUBTLE, false);
        add(jobPanel, jobDetail, 4);
        cancel = button("Cancel conversion", false);
        cancel.setOnClickListener(view -> startService(new Intent(this, SeparationService.class)
                .setAction(SeparationService.ACTION_CANCEL)));
        add(jobPanel, cancel, 12);

        resultPanel = panel();
        add(content, resultPanel, 14);
        TextView result = label("Isolated vocals", 17, TEXT, true);
        if (Build.VERSION.SDK_INT >= 28) {
            result.setAccessibilityHeading(true);
        }
        add(resultPanel, result, 0);
        resultName = label("", 15, SUBTLE, false);
        resultName.setMaxLines(2);
        resultName.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        add(resultPanel, resultName, 4);

        seek = new SeekBar(this);
        seek.setMax(1);
        seek.setContentDescription("Playback position");
        seek.setProgressTintList(ColorStateList.valueOf(ACCENT));
        seek.setThumbTintList(ColorStateList.valueOf(ACCENT));
        seek.setEnabled(false);
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar bar, int position, boolean fromUser) {
                if (fromUser && playerReady) {
                    playbackTime.setText(time(position) + " / " + time(player.getDuration()));
                    if (!scrubbing) {
                        player.seekTo(position);
                    }
                }
            }

            @Override
            public void onStartTrackingTouch(SeekBar bar) {
                scrubbing = true;
            }

            @Override
            public void onStopTrackingTouch(SeekBar bar) {
                if (playerReady) {
                    player.seekTo(bar.getProgress());
                }
                scrubbing = false;
            }
        });
        add(resultPanel, seek, 7);
        playbackTime = label("0:00", 13, SUBTLE, false);
        playbackTime.setGravity(Gravity.END);
        add(resultPanel, playbackTime, 0);
        play = button("Play", false);
        play.setOnClickListener(view -> togglePlayback());
        save = button("Save WAV", true);
        save.setOnClickListener(view -> chooseDestination());
        LinearLayout actions = new LinearLayout(this);
        LinearLayout.LayoutParams left = new LinearLayout.LayoutParams(0, -2, 1);
        left.rightMargin = dp(8);
        actions.addView(play, left);
        actions.addView(save, new LinearLayout.LayoutParams(0, -2, 1));
        add(resultPanel, actions, 10);

        TextView offline = label("Vocal separation runs on your device", 13, SUBTLE, false);
        offline.setGravity(Gravity.CENTER);
        add(content, offline, 19);
    }

    private void chooseSong() {
        Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("audio/*");
        startActivityForResult(pick, PICK_AUDIO);
    }

    private void chooseYoutubeLink() {
        EditText link = new EditText(this);
        link.setSingleLine(true);
        link.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        link.setHint("https://youtu.be/…");
        link.setContentDescription("YouTube video link");
        if (selectedSong != null && "https".equals(selectedSong.getScheme())) {
            link.setText(selectedSong.toString());
            link.setSelectAllOnFocus(true);
        }
        FrameLayout field = new FrameLayout(this);
        field.setPadding(dp(22), dp(8), dp(22), 0);
        field.addView(link, new FrameLayout.LayoutParams(-1, -2));
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("YouTube video link")
                .setMessage("The app downloads the audio before isolating the vocals.")
                .setView(field)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Use link", null)
                .create();
        dialog.setOnShowListener(ignored -> {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
                try {
                    selectedSong = Uri.parse(YouTubeAudio.canonicalUrl(link.getText().toString()));
                    selectedName = "YouTube video · " + selectedSong.getQueryParameter("v");
                    selectedAt = SeparationService.state();
                    dialog.dismiss();
                    render();
                } catch (IllegalArgumentException exception) {
                    link.setError(exception.getMessage());
                }
            });
            link.requestFocus();
        });
        if (dialog.getWindow() != null) {
            dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE);
        }
        dialog.show();
    }

    private void startConversion() {
        if (selectedSong == null || SeparationService.state().busy() || startingFrom != null || saving) {
            return;
        }
        resetPlayer();
        startingFrom = SeparationService.state();
        selectedAt = null;
        Intent command = new Intent(this, SeparationService.class)
                .setAction(SeparationService.ACTION_START)
                .setData(selectedSong)
                .putExtra(SeparationService.EXTRA_NAME, selectedName);
        if ("content".equals(selectedSong.getScheme())) {
            command.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        }
        try {
            startForegroundService(command);
        } catch (IllegalStateException | SecurityException exception) {
            startingFrom = null;
            Toast.makeText(this, "Could not start the conversion.", Toast.LENGTH_LONG).show();
        }
        render();
    }

    private void updateState() {
        SeparationService.State current = SeparationService.state();
        if (startingFrom != null && current != startingFrom) {
            startingFrom = null;
        }
        if (current != displayed) {
            render();
        }
    }

    private void render() {
        SeparationService.State state = SeparationService.state();
        displayed = state;
        boolean busy = state.busy() || startingFrom != null;
        boolean showOutcome = selectedAt != state
                && (state.phase == SeparationService.Phase.FAILED
                    || state.phase == SeparationService.Phase.CANCELLED);
        choose.setEnabled(!busy && !saving);
        youtube.setEnabled(!busy && !saving);
        String source = busy && !state.song.isEmpty() ? state.song : selectedName;
        sourceName.setText(source);
        sourceName.setVisibility(source == null ? View.GONE : View.VISIBLE);
        start.setEnabled(selectedSong != null && !busy && !saving);
        jobPanel.setVisibility(busy || showOutcome ? View.VISIBLE : View.GONE);
        cancel.setVisibility(busy ? View.VISIBLE : View.GONE);
        cancel.setEnabled(startingFrom == null && state.phase != SeparationService.Phase.CANCELLING);
        conversionProgress.setVisibility(busy ? View.VISIBLE : View.GONE);
        boolean waitingForDownload = state.phase == SeparationService.Phase.DOWNLOADING && state.percent == 0;
        jobPercent.setVisibility(busy && !waitingForDownload ? View.VISIBLE : View.GONE);
        jobPercent.setText(state.percent + "%");
        conversionProgress.setIndeterminate(waitingForDownload);
        conversionProgress.setProgress(state.percent);
        jobDetail.setTextColor(SUBTLE);

        if (busy) {
            switch (state.phase) {
                case DOWNLOADING: jobTitle.setText("Downloading YouTube audio…"); break;
                case CANCELLING: jobTitle.setText("Cancelling…"); break;
                case SEPARATING:
                    jobTitle.setText("Isolating vocals…");
                    break;
                default: jobTitle.setText("Reading audio…");
            }
            jobDetail.setText("Longer songs may take a few minutes.");
        } else if (state.phase == SeparationService.Phase.FAILED) {
            jobTitle.setText("Conversion failed");
            jobDetail.setTextColor(ERROR);
            jobDetail.setText(state.error);
        } else if (state.phase == SeparationService.Phase.CANCELLED) {
            jobTitle.setText("Conversion cancelled");
            jobDetail.setText("You can start again when you’re ready.");
        }

        boolean result = !busy && SeparationService.resultFile(this).isFile();
        resultPanel.setVisibility(result ? View.VISIBLE : View.GONE);
        if (result) {
            resultName.setText(getSharedPreferences(SeparationService.PREFS, MODE_PRIVATE)
                    .getString(SeparationService.RESULT_NAME, "Last conversion"));
        }
        save.setEnabled(!saving);
        save.setText(saving ? "Saving…" : "Save WAV");
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (result != RESULT_OK || data == null || data.getData() == null) {
            return;
        }
        Uri uri = data.getData();
        if (request == PICK_AUDIO) {
            selectedSong = uri;
            selectedName = displayName(uri);
            selectedAt = SeparationService.state();
            render();
        } else if (request == SAVE_WAV) {
            saveTo(uri);
        }
    }

    private String displayName(Uri uri) {
        try (Cursor cursor = getContentResolver().query(uri,
                new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                String name = cursor.getString(0);
                if (name != null && !name.trim().isEmpty()) {
                    return name;
                }
            }
        } catch (RuntimeException ignored) {
            // Some document providers omit display names.
        }
        return "Selected song";
    }

    private void chooseDestination() {
        String name = getSharedPreferences(SeparationService.PREFS, MODE_PRIVATE)
                .getString(SeparationService.RESULT_NAME, "Song");
        name = name.replaceFirst("(?i)\\.(mp3|wav|m4a|mp4|aac|flac|ogg|opus|webm|3gp|amr|aif|aiff|alac)$", "");
        if (name.codePointCount(0, name.length()) > 60) {
            name = name.substring(0, name.offsetByCodePoints(0, 60));
        }
        name = name.replaceAll("[\\\\/:*?\"<>|]", "_");
        startActivityForResult(new Intent(Intent.ACTION_CREATE_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE).setType("audio/wav")
                .putExtra(Intent.EXTRA_TITLE, name + " - Vocals.wav"), SAVE_WAV);
    }

    private void saveTo(Uri location) {
        if (saving) {
            return;
        }
        saving = true;
        render();
        new Thread(() -> {
            boolean success = false;
            try (FileInputStream input = new FileInputStream(SeparationService.resultFile(this));
                 OutputStream output = getContentResolver().openOutputStream(location, "wt")) {
                if (output == null) {
                    throw new IOException("The destination could not be opened.");
                }
                byte[] bytes = new byte[64 * 1024];
                int count;
                while ((count = input.read(bytes)) != -1) {
                    output.write(bytes, 0, count);
                }
                output.flush();
                success = true;
            } catch (IOException | RuntimeException ignored) {
                success = false;
            }
            boolean saved = success;
            runOnUiThread(() -> {
                saving = false;
                render();
                Toast.makeText(this, saved ? "Vocals saved" : "Could not save the WAV file.",
                        saved ? Toast.LENGTH_SHORT : Toast.LENGTH_LONG).show();
            });
        }, "save-vocals").start();
    }

    private void togglePlayback() {
        if (playerReady) {
            if (player.isPlaying()) {
                player.pause();
            } else {
                player.start();
            }
            updatePlayback();
            return;
        }
        if (player != null) {
            return;
        }

        try {
            File file = SeparationService.resultFile(this);
            player = new MediaPlayer();
            player.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build());
            player.setDataSource(file.getAbsolutePath());
            player.setOnPreparedListener(ready -> {
                playerReady = true;
                seek.setMax(ready.getDuration());
                seek.setEnabled(true);
                ready.start();
                updatePlayback();
            });
            player.setOnCompletionListener(done -> {
                done.seekTo(0);
                updatePlayback();
            });
            player.setOnErrorListener((failed, what, extra) -> {
                playbackFailed();
                return true;
            });
            play.setText("Loading…");
            play.setEnabled(false);
            player.prepareAsync();
        } catch (IOException | IllegalStateException exception) {
            playbackFailed();
        }
    }

    private void playbackFailed() {
        resetPlayer();
        Toast.makeText(this, "Could not play the vocal track.", Toast.LENGTH_SHORT).show();
    }

    private void updatePlayback() {
        if (!playerReady) {
            return;
        }
        play.setEnabled(true);
        play.setText(player.isPlaying() ? "Pause" : "Play");
        if (!scrubbing) {
            int position = player.getCurrentPosition();
            seek.setProgress(position);
            playbackTime.setText(time(position) + " / " + time(player.getDuration()));
        }
    }

    private void resetPlayer() {
        if (player != null) {
            player.release();
            player = null;
        }
        playerReady = false;
        scrubbing = false;
        play.setText("Play");
        play.setEnabled(true);
        seek.setProgress(0);
        seek.setEnabled(false);
        playbackTime.setText("0:00");
    }

    private static String time(int milliseconds) {
        int seconds = milliseconds / 1000;
        return String.format(Locale.getDefault(), "%d:%02d", seconds / 60, seconds % 60);
    }

    private LinearLayout column() {
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        return column;
    }

    private LinearLayout panel() {
        LinearLayout panel = column();
        panel.setPadding(dp(16), dp(15), dp(16), dp(16));
        panel.setBackground(shape(SURFACE, BORDER, 20));
        return panel;
    }

    private TextView label(String value, int size, int color, boolean strong) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(color);
        if (strong) {
            view.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        }
        return view;
    }

    private Button button(String value, boolean primary) {
        Button button = new Button(this);
        button.setText(value);
        button.setTextSize(15);
        button.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        button.setAllCaps(false);
        button.setLetterSpacing(0);
        button.setMinHeight(dp(50));
        button.setMinimumHeight(dp(50));
        button.setPadding(dp(12), dp(6), dp(12), dp(6));
        button.setStateListAnimator(null);
        int[][] states = {{-android.R.attr.state_enabled}, {}};
        int[] fill = {0xff2e2938, primary ? ACCENT : 0xff2b2636};
        int[] text = {0xffa197af, primary ? ACCENT_INK : TEXT};
        GradientDrawable background = shape(Color.TRANSPARENT, primary ? Color.TRANSPARENT : BORDER, 14);
        background.setColor(new ColorStateList(states, fill));
        button.setTextColor(new ColorStateList(states, text));
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(0x35ffffff), background, null));
        return button;
    }

    private GradientDrawable shape(int fill, int stroke, int radius) {
        GradientDrawable background = new GradientDrawable();
        background.setColor(fill);
        background.setCornerRadius(dp(radius));
        background.setStroke(dp(1), stroke);
        return background;
    }

    private void add(LinearLayout parent, View child, int gap) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = dp(gap);
        parent.addView(child, params);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
