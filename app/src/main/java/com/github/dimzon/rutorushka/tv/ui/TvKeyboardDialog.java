package com.github.dimzon.rutorushka.tv.ui;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputType;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.TextWatcher;
import android.text.method.TransformationMethod;
import android.text.style.RelativeSizeSpan;
import android.text.style.SuperscriptSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.GridLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatDialog;
import androidx.core.content.ContextCompat;

import com.github.dimzon.rutorushka.tv.R;
import com.github.dimzon.rutorushka.tv.databinding.DialogTvKeyboardBinding;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Compact in-app TV keyboard. It deliberately does not use InputMethodService or the system IME.
 * All key focus, suggestions and text mutation are owned by this dialog.
 *
 * <p>Character pages are RU, EN and 123 (digits, IP separators and IPv6 hex letters), plus a
 * symbols page. The language key cycles RU → EN → 123; numeric input fields start on 123.</p>
 */
public final class TvKeyboardDialog extends AppCompatDialog {
    /** Character grid is 4 rows by 11 columns on every page. */
    private static final int ROWS = 4;
    private static final int COLUMNS = 11;
    private static final String RU_KEYS =
            "\u0439\u0446\u0443\u043A\u0435\u043D\u0433\u0448\u0449\u0437\u0445"
            + "\u0444\u044B\u0432\u0430\u043F\u0440\u043E\u043B\u0434\u0436\u044D"
            + "\u044F\u0447\u0441\u043C\u0438\u0442\u044C\u0431\u044E.,"
            + "\u0451\u044A\u0457\u0456\u0454\u0491:;/@-";
    private static final String EN_KEYS =
            "1234567890-"
            + "qwertyuiop_"
            + "asdfghjkl/;"
            + "zxcvbnm.,@:";
    private static final String SYMBOL_KEYS =
            "~`•™©°¢®«»&*\"'=_()[]:;"
            + "^/|\\{}<>+-#$%?¿¡£€—–…№";
    /** Digits plus separators for ports/IPs and hex letters for IPv6. */
    private static final String NUMBER_KEYS =
            "1234567890"
            + ".,:/-+*#()"
            + "abcdef_=@%"
            + "[]{}<>~^&|!?'\"";

    public interface SuggestionProvider {
        @NonNull
        List<String> suggestions(@NonNull String query);
    }

    public interface OnSuggestionSelectedListener {
        void onSuggestionSelected(@NonNull String value);
    }

    public interface OnDoneListener {
        void onDone();
    }

    public interface OnVoiceRequestedListener {
        void onVoiceRequested();
    }

    private enum Action {
        CHARACTER, SHIFT, LANGUAGE, SYMBOLS, SPACE, BACKSPACE, CLEAR, BACK, LEFT, RIGHT, DONE
    }

    private final EditText target;
    private final SuggestionProvider suggestionProvider;
    private final OnSuggestionSelectedListener suggestionListener;
    private final OnDoneListener doneListener;
    private final OnVoiceRequestedListener voiceListener;
    private final DialogTvKeyboardBinding binding;
    private final GridLayout grid;
    private final LinearLayout suggestionsContainer;
    private final List<TvKey> keys = new ArrayList<>();
    private final List<View> suggestionViews = new ArrayList<>();
    private final Map<Action, TvKey> actionKeys = new EnumMap<>(Action.class);
    private final TvKey[][] characterKeys = new TvKey[ROWS][COLUMNS];
    private final Handler handler = new Handler(Looper.getMainLooper());

    private boolean russian = true;
    private boolean numeric;
    private boolean symbols;
    private boolean shift;
    private boolean caps;
    private boolean mutating;
    private boolean watchingTarget;
    private long lastShiftClick;
    private final TextWatcher targetWatcher = new TextWatcher() {
        @Override
        public void beforeTextChanged(CharSequence s, int start, int count, int after) {
        }

        @Override
        public void onTextChanged(CharSequence s, int start, int before, int count) {
        }

        @Override
        public void afterTextChanged(Editable editable) {
            if (!mutating) {
                binding.keyboardPreview.setPreview(target.getText(), target.getHint(),
                        target.getSelectionStart());
                refreshSuggestions();
            }
        }
    };
    private final TextWatcher previewWatcher = new TextWatcher() {
        @Override
        public void beforeTextChanged(CharSequence s, int start, int count, int after) {
        }

        @Override
        public void onTextChanged(CharSequence s, int start, int before, int count) {
        }

        @Override
        public void afterTextChanged(Editable editable) {
            if (mutating) {
                return;
            }
            mutating = true;
            target.setText(editable);
            target.setSelection(binding.keyboardPreview.getSelectionStart());
            mutating = false;
            refreshSuggestions();
        }
    };

    public TvKeyboardDialog(@NonNull Context context, @NonNull EditText target,
                            @Nullable SuggestionProvider suggestionProvider,
                            @Nullable OnSuggestionSelectedListener suggestionListener,
                            @Nullable OnDoneListener doneListener,
                            @Nullable OnVoiceRequestedListener voiceListener) {
        super(context, R.style.Theme_Rutorushka_ChoiceDialog);
        this.target = target;
        int inputClass = target.getInputType() & InputType.TYPE_MASK_CLASS;
        if (inputClass == InputType.TYPE_CLASS_NUMBER
                || inputClass == InputType.TYPE_CLASS_PHONE) {
            russian = false;
            numeric = true;
        }
        this.suggestionProvider = suggestionProvider;
        this.suggestionListener = suggestionListener;
        this.doneListener = doneListener;
        this.voiceListener = voiceListener;
        // The dialog theme is a static style; without this the keyboard would always use the
        // default green palette instead of the selected color scheme.
        FullscreenActivity.applyColorScheme(getContext().getTheme());
        binding = DialogTvKeyboardBinding.inflate(getLayoutInflater());
        setContentView(binding.getRoot());
        grid = binding.keyboardGrid;
        suggestionsContainer = binding.keyboardSuggestions;
        binding.keyboardVoice.setVisibility(voiceListener == null ? View.GONE : View.VISIBLE);
        binding.keyboardVoice.setOnClickListener(ignored -> {
            if (voiceListener != null) {
                voiceListener.onVoiceRequested();
            }
        });
        setOnKeyListener((dialog, keyCode, event) -> {
            if (keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_ESCAPE) {
                if (event.getAction() == KeyEvent.ACTION_UP) {
                    dismiss();
                }
                return true;
            }
            return false;
        });
        setOnShowListener(ignored -> {
            // show() posts the callback; the dialog may already be dismissed (for example when
            // the owning view was detached in the same frame), and its callbacks must not run.
            if (!isShowing()) {
                return;
            }
            rebuildGrid();
            refreshSuggestions();
            updatePreview();
            configureWindow();
            focusInitialTarget();
            binding.getRoot().post(this::fitKeyboardToScreen);
        });
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (dispatchMediaKey(event)) {
            return true;
        }
        if (handlePhysicalEditorKey(event)) {
            return true;
        }
        if (event != null && event.getAction() == KeyEvent.ACTION_DOWN
                && event.getRepeatCount() == 0 && !isControlKey(event.getKeyCode())) {
            int unicode = event.getUnicodeChar();
            if (unicode != 0) {
                commitText(String.valueOf((char) unicode));
                return true;
            }
        }
        return super.dispatchKeyEvent(event);
    }

    private boolean handlePhysicalEditorKey(KeyEvent event) {
        if (event == null) {
            return false;
        }
        int keyCode = event.getKeyCode();
        if (event.isCtrlPressed() && event.getAction() == KeyEvent.ACTION_DOWN
                && event.getRepeatCount() == 0) {
            switch (keyCode) {
                case KeyEvent.KEYCODE_V:
                    pasteFromClipboard();
                    return true;
                case KeyEvent.KEYCODE_C:
                    copySelectionToClipboard(false);
                    return true;
                case KeyEvent.KEYCODE_X:
                    copySelectionToClipboard(true);
                    return true;
                case KeyEvent.KEYCODE_A:
                    binding.keyboardPreview.setSelection(
                            0, binding.keyboardPreview.getText().length());
                    syncTargetSelection();
                    return true;
                default:
                    return false;
            }
        }
        if (keyCode == KeyEvent.KEYCODE_DEL) {
            if (event.getAction() == KeyEvent.ACTION_DOWN) {
                backspace();
            }
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_FORWARD_DEL) {
            if (event.getAction() == KeyEvent.ACTION_DOWN) {
                deleteForward();
            }
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_MOVE_HOME
                || keyCode == KeyEvent.KEYCODE_MOVE_END) {
            if (event.getAction() == KeyEvent.ACTION_DOWN) {
                binding.keyboardPreview.setSelection(
                        keyCode == KeyEvent.KEYCODE_MOVE_HOME
                                ? 0 : binding.keyboardPreview.getText().length());
                syncTargetSelection();
            }
            return true;
        }
        return false;
    }

    private void pasteFromClipboard() {
        ClipboardManager clipboard = (ClipboardManager) getContext()
                .getSystemService(Context.CLIPBOARD_SERVICE);
        if (clipboard == null || !clipboard.hasPrimaryClip()
                || clipboard.getPrimaryClip() == null
                || clipboard.getPrimaryClip().getItemCount() == 0) {
            return;
        }
        CharSequence value = clipboard.getPrimaryClip().getItemAt(0)
                .coerceToText(getContext());
        if (value.length() > 0) {
            commitText(value);
        }
    }

    private void copySelectionToClipboard(boolean cut) {
        int start = clamp(binding.keyboardPreview.getSelectionStart(),
                binding.keyboardPreview.getText().length());
        int end = clamp(binding.keyboardPreview.getSelectionEnd(),
                binding.keyboardPreview.getText().length());
        if (start == end) {
            return;
        }
        CharSequence value = binding.keyboardPreview.getText().subSequence(start, end);
        ClipboardManager clipboard = (ClipboardManager) getContext()
                .getSystemService(Context.CLIPBOARD_SERVICE);
        if (clipboard != null) {
            clipboard.setPrimaryClip(ClipData.newPlainText(
                    getContext().getString(R.string.app_name), value));
        }
        if (cut) {
            binding.keyboardPreview.getText().delete(start, end);
            binding.keyboardPreview.setSelection(start);
            binding.keyboardPreview.scrollCaretIntoView();
        }
    }

    private void syncTargetSelection() {
        mutating = true;
        target.setSelection(binding.keyboardPreview.getSelectionStart());
        mutating = false;
    }

    private boolean dispatchMediaKey(KeyEvent event) {
        if (event == null) {
            return false;
        }
        Action action;
        switch (event.getKeyCode()) {
            case KeyEvent.KEYCODE_MENU:
            case KeyEvent.KEYCODE_MEDIA_STOP:
                action = Action.LANGUAGE;
                break;
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
            case KeyEvent.KEYCODE_MEDIA_PLAY:
                action = Action.DONE;
                break;
            case KeyEvent.KEYCODE_MEDIA_FAST_FORWARD:
            case KeyEvent.KEYCODE_VOLUME_UP:
                action = Action.SPACE;
                break;
            case KeyEvent.KEYCODE_MEDIA_REWIND:
            case KeyEvent.KEYCODE_VOLUME_DOWN:
                action = Action.BACKSPACE;
                break;
            default:
                return false;
        }
        TvKey key = actionKeys.get(action);
        if (key == null) {
            return false;
        }
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            if (event.getRepeatCount() == 0) {
                key.view.setPressed(true);
                key.view.performClick();
            } else if (action == Action.SPACE || action == Action.BACKSPACE
                    || action == Action.DONE) {
                key.view.performClick();
            }
            return true;
        }
        if (event.getAction() == KeyEvent.ACTION_UP) {
            key.view.setPressed(false);
            return true;
        }
        return false;
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (!watchingTarget) {
            target.addTextChangedListener(targetWatcher);
            binding.keyboardPreview.addTextChangedListener(previewWatcher);
            watchingTarget = true;
        }
    }

    @Override
    protected void onStop() {
        if (watchingTarget) {
            target.removeTextChangedListener(targetWatcher);
            binding.keyboardPreview.removeTextChangedListener(previewWatcher);
            watchingTarget = false;
        }
        handler.removeCallbacksAndMessages(null);
        super.onStop();
    }

    private void configureWindow() {
        Window window = getWindow();
        if (window == null) {
            return;
        }
        window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING);
        WindowManager.LayoutParams params = window.getAttributes();
        int maxWidth = Math.round(
                getContext().getResources().getDisplayMetrics().widthPixels * 0.94f);
        // The keyboard is a fixed 4×11 grid: it must not follow the interface scale, otherwise
        // large scale values squeeze the cells and clip glyphs.
        int compactWidth = getContext().getResources().getDimensionPixelSize(
                R.dimen.tv_keyboard_width);
        boolean expanded = usesSideSuggestions();
        params.width = expanded ? maxWidth : Math.min(compactWidth, maxWidth);
        params.height = WindowManager.LayoutParams.WRAP_CONTENT;
        params.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        window.setAttributes(params);
    }

    /**
     * Only the search field supplies suggestions. That keyboard opens wide with history in a
     * side column; every other field keeps the compact layout.
     */
    private boolean usesSideSuggestions() {
        return suggestionProvider != null;
    }

    /**
     * At large interface scales the six keyboard rows can be taller than the display. Measure the
     * full content and cap the grid ScrollView so the dialog stays inside the screen and the
     * bottom action row remains reachable.
     */
    private void fitKeyboardToScreen() {
        if (!isShowing()) {
            return;
        }
        View root = binding.getRoot();
        View scroll = binding.keyboardScroll;
        if (root.getWidth() <= 0) {
            root.post(this::fitKeyboardToScreen);
            return;
        }
        ViewGroup.LayoutParams params = scroll.getLayoutParams();
        params.height = ViewGroup.LayoutParams.WRAP_CONTENT;
        scroll.setLayoutParams(params);

        int widthSpec = View.MeasureSpec.makeMeasureSpec(
                root.getWidth(), View.MeasureSpec.EXACTLY);
        int heightSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED);
        root.measure(widthSpec, heightSpec);

        int fullHeight = root.getMeasuredHeight();
        int maxHeight = Math.round(
                getContext().getResources().getDisplayMetrics().heightPixels * 0.94f);
        if (fullHeight > maxHeight) {
            int fixedHeight = fullHeight - scroll.getMeasuredHeight();
            params.height = Math.max(0, maxHeight - fixedHeight);
            scroll.setLayoutParams(params);
        }
    }

    private void rebuildGrid() {
        grid.removeAllViews();
        keys.clear();
        actionKeys.clear();
        for (TvKey[] row : characterKeys) {
            java.util.Arrays.fill(row, null);
        }
        String[] characters = currentCharacters();
        for (int row = 0; row < ROWS; row++) {
            for (int column = 0; column < COLUMNS; column++) {
                String value = characters[row * COLUMNS + column];
                TvKey key = addKey(Action.CHARACTER, value, row, column, 1);
                characterKeys[row][column] = key;
            }
        }
        int column = 0;
        column = addControl(Action.LANGUAGE, languageLabel(), ROWS, column, 2);
        column = addControl(Action.SHIFT, "⇧", ROWS, column, 1);
        column = addControl(Action.SYMBOLS, "#$%", ROWS, column, 1);
        column = addControl(Action.SPACE, getContext().getString(R.string.keyboard_space),
                ROWS, column, 2);
        column = addControl(Action.BACKSPACE, getContext().getString(R.string.keyboard_backspace),
                ROWS, column, 2);
        addControl(Action.CLEAR, getContext().getString(R.string.keyboard_clear),
                ROWS, column, 3);

        column = 0;
        column = addControl(Action.BACK, getContext().getString(R.string.close),
                ROWS + 1, column, 4);
        column = addControl(Action.LEFT, "◀", ROWS + 1, column, 1);
        column = addControl(Action.RIGHT, "▶", ROWS + 1, column, 1);
        addControl(Action.DONE, getContext().getString(R.string.keyboard_done),
                ROWS + 1, column, 5);
        configureFocusGraph();
        updateKeyLabels();
    }

    private String[] currentCharacters() {
        String keys = symbols ? SYMBOL_KEYS
                : numeric ? NUMBER_KEYS
                : (russian ? RU_KEYS : EN_KEYS);
        // String.split("") adds a leading empty element on older runtimes (e.g. API 24),
        // which shifted every row and dropped the last key. Build the array explicitly.
        String[] characters = new String[keys.length()];
        for (int i = 0; i < characters.length; i++) {
            characters[i] = keys.substring(i, i + 1);
        }
        return characters;
    }

    private int addControl(Action action, String label, int row, int column, int span) {
        addKey(action, label, row, column, span);
        return column + span;
    }

    /** Keys always use the bundled Play font, independent of the interface font setting. */
    private void applyKeyTypeface(TextView view) {
        Typeface typeface = UiApplier.INSTANCE.getPlayTypeface(getContext(), false);
        if (typeface != null) {
            view.setTypeface(typeface);
        }
    }

    private TvKey addKey(Action action, String value, int row, int column, int span) {
        TextView view = new TextView(getContext());
        view.setId(View.generateViewId());
        view.setGravity(Gravity.CENTER);
        view.setSingleLine(true);
        view.setAllCaps(false);
        view.setText(value);
        view.setTextSize(TypedValue.COMPLEX_UNIT_DIP,
                action == Action.CHARACTER ? 20f : 14f);
        applyKeyTypeface(view);
        int icon = keyIcon(action);
        if (icon != 0) {
            view.setCompoundDrawablesRelativeWithIntrinsicBounds(icon, 0, 0, 0);
            view.setCompoundDrawablePadding(
                    Math.round(4 * getContext().getResources().getDisplayMetrics().density));
        }
        view.setTextColor(getContext().getColor(R.color.text_primary));
        view.setBackgroundResource(R.drawable.bg_tv_keyboard_key);
        view.setFocusable(true);
        view.setFocusableInTouchMode(true);
        view.setClickable(true);
        view.setMinHeight(Math.round(39 * getContext().getResources().getDisplayMetrics().density));
        int padding = Math.round(2 * getContext().getResources().getDisplayMetrics().density);
        view.setPadding(padding, padding, padding, padding);

        GridLayout.LayoutParams params = new GridLayout.LayoutParams();
        params.width = 0;
        params.height = GridLayout.LayoutParams.WRAP_CONTENT;
        params.columnSpec = GridLayout.spec(column, span, 1f);
        params.rowSpec = GridLayout.spec(row);
        int margin = Math.round(2 * getContext().getResources().getDisplayMetrics().density);
        params.setMargins(margin, margin, margin, margin);
        view.setLayoutParams(params);

        TvKey key = new TvKey(action, value, view, row, column);
        keys.add(key);
        if (action != Action.CHARACTER) {
            actionKeys.put(action, key);
        }
        view.setOnClickListener(ignored -> onKeyClick(key));
        view.setOnLongClickListener(clicked -> onKeyLongClick(key));
        grid.addView(view);
        return key;
    }

    private static int keyIcon(Action action) {
        switch (action) {
            case LANGUAGE:
                return R.drawable.keyboard_key_icon_menu;
            case SPACE:
                return R.drawable.keyboard_key_icon_fast_forward;
            case BACKSPACE:
                return R.drawable.keyboard_key_icon_rewind;
            case BACK:
                return R.drawable.keyboard_key_icon_back;
            case DONE:
                return R.drawable.keyboard_key_icon_play;
            default:
                return 0;
        }
    }

    private void onKeyClick(TvKey key) {
        long now = android.os.SystemClock.elapsedRealtime();
        switch (key.action) {
            case CHARACTER:
                String value = key.value;
                commitText(shift || caps ? value.toUpperCase(Locale.getDefault()) : value);
                if (shift && !caps) {
                    shift = false;
                    updateKeyLabels();
                }
                break;
            case SHIFT:
                handleShiftClick(now);
                break;
            case LANGUAGE:
                symbols = false;
                if (numeric) {
                    numeric = false;
                    russian = true;
                } else if (russian) {
                    russian = false;
                } else {
                    numeric = true;
                }
                rebuildAndRefresh();
                focusAction(Action.LANGUAGE);
                break;
            case SYMBOLS:
                symbols = !symbols;
                rebuildAndRefresh();
                focusAction(Action.SYMBOLS);
                break;
            case SPACE:
                commitText(" ");
                break;
            case BACKSPACE:
                backspace();
                break;
            case CLEAR:
                binding.keyboardPreview.getText().clear();
                binding.keyboardPreview.setSelection(0);
                break;
            case BACK:
                dismiss();
                break;
            case LEFT:
                moveCursor(-1);
                break;
            case RIGHT:
                moveCursor(1);
                break;
            case DONE:
                dismiss();
                if (doneListener != null) {
                    doneListener.onDone();
                }
                break;
        }
    }

    private boolean onKeyLongClick(TvKey key) {
        if (key.action == Action.SHIFT) {
            caps = !caps;
            shift = caps;
            updateKeyLabels();
            return true;
        }
        if (key.action == Action.CHARACTER && key.alternate != null) {
            commitText(shift || caps
                    ? key.alternate.toUpperCase(Locale.getDefault()) : key.alternate);
            return true;
        }
        if (key.action == Action.BACKSPACE || key.action == Action.LEFT
                || key.action == Action.RIGHT) {
            startRepeat(key.view);
            return true;
        }
        return false;
    }

    private void handleShiftClick(long now) {
        if (now - lastShiftClick < 300) {
            caps = !caps;
            shift = caps;
        } else {
            shift = !shift;
        }
        lastShiftClick = now;
        updateKeyLabels();
    }

    private void startRepeat(View view) {
        Runnable repeat = new Runnable() {
            @Override
            public void run() {
                if (!isShowing() || !view.isPressed()) {
                    return;
                }
                view.performClick();
                handler.postDelayed(this, 80);
            }
        };
        handler.postDelayed(repeat, 500);
    }

    private void commitText(CharSequence value) {
        Editable text = binding.keyboardPreview.getText();
        int start = clamp(binding.keyboardPreview.getSelectionStart(), text.length());
        int end = clamp(binding.keyboardPreview.getSelectionEnd(), text.length());
        text.replace(start, end, value);
        binding.keyboardPreview.setSelection(start + value.length());
        binding.keyboardPreview.scrollCaretIntoView();
    }

    private void backspace() {
        Editable text = binding.keyboardPreview.getText();
        int start = clamp(binding.keyboardPreview.getSelectionStart(), text.length());
        int end = clamp(binding.keyboardPreview.getSelectionEnd(), text.length());
        if (start != end) {
            text.delete(start, end);
            binding.keyboardPreview.setSelection(start);
        } else if (start > 0) {
            text.delete(start - 1, start);
            binding.keyboardPreview.setSelection(start - 1);
        }
        binding.keyboardPreview.scrollCaretIntoView();
    }

    private void deleteForward() {
        Editable text = binding.keyboardPreview.getText();
        int start = clamp(binding.keyboardPreview.getSelectionStart(), text.length());
        int end = clamp(binding.keyboardPreview.getSelectionEnd(), text.length());
        if (start != end) {
            text.delete(start, end);
            binding.keyboardPreview.setSelection(start);
        } else if (start < text.length()) {
            text.delete(start, start + 1);
        }
        binding.keyboardPreview.scrollCaretIntoView();
    }

    private void moveCursor(int delta) {
        int position = clamp(
                binding.keyboardPreview.getSelectionStart() + delta,
                binding.keyboardPreview.getText().length());
        binding.keyboardPreview.setSelection(position);
        binding.keyboardPreview.scrollCaretIntoView();
        mutating = true;
        target.setSelection(position);
        mutating = false;
    }

    private int clamp(int value, int max) {
        return Math.max(0, Math.min(value, max));
    }

    private void updatePreview() {
        // Keep password/number transformations applied to the preview. The underlying Editable
        // stays raw, so editing and syncing back to the target remain correct. Applying a
        // transformation can trigger a text-change callback; suppress syncing during that step.
        TransformationMethod transformation = target.getTransformationMethod();
        if (binding.keyboardPreview.getTransformationMethod() != transformation) {
            mutating = true;
            try {
                binding.keyboardPreview.setTransformationMethod(transformation);
            } finally {
                mutating = false;
            }
        }
        binding.keyboardPreview.setPreview(target.getText(), target.getHint(),
                target.getSelectionStart());
    }

    private void refreshSuggestions() {
        // Suggestions come from the owning fragment via a callback. When the dialog outlives
        // that fragment (rotation, navigation in the same frame as show()), the provider must not
        // be touched: it may dereference the fragment context and crash.
        if (!isShowing() || getContext() == null) {
            return;
        }
        View focused = getCurrentFocus();
        boolean suggestionFocused = focused != null && suggestionViews.contains(focused);
        suggestionsContainer.removeAllViews();
        suggestionViews.clear();
        String query = binding.keyboardPreview.getText().toString();
        List<String> suggestions = suggestionProvider == null
                ? new ArrayList<>() : suggestionProvider.suggestions(query);
        int count = Math.min(5, suggestions.size());
        boolean side = usesSideSuggestions();
        if (side) {
            addSuggestionHeader();
        }
        for (int index = 0; index < count; index++) {
            String value = suggestions.get(index);
            if (value == null || value.trim().isEmpty()) {
                continue;
            }
            TextView view = new TextView(getContext());
            view.setId(View.generateViewId());
            view.setText(value);
            view.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16f);
            view.setTextColor(getContext().getColor(R.color.text_primary));
            view.setGravity(Gravity.CENTER_VERTICAL);
            if (side) {
                view.setMaxLines(2);
            } else {
                view.setSingleLine(true);
            }
            view.setEllipsize(android.text.TextUtils.TruncateAt.END);
            view.setBackgroundResource(R.drawable.bg_settings_option);
            view.setFocusable(true);
            view.setFocusableInTouchMode(true);
            view.setClickable(true);
            view.setMinHeight(Math.round((side ? 44 : 36)
                    * getContext().getResources().getDisplayMetrics().density));
            int padding = Math.round(9 * getContext().getResources().getDisplayMetrics().density);
            int verticalPadding = side
                    ? Math.round(4 * getContext().getResources().getDisplayMetrics().density) : 0;
            view.setPadding(padding, verticalPadding, padding, verticalPadding);
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT);
            params.setMargins(0, 0, 0,
                    Math.round(2 * getContext().getResources().getDisplayMetrics().density));
            view.setLayoutParams(params);
            view.setOnClickListener(ignored -> {
                binding.keyboardPreview.setPreview(value, target.getHint(), value.length());
                if (suggestionListener != null) {
                    suggestionListener.onSuggestionSelected(value);
                }
                dismiss();
            });
            suggestionsContainer.addView(view);
            suggestionViews.add(view);
        }
        int oldVisibility = suggestionsContainer.getVisibility();
        int newVisibility = side ? View.VISIBLE : View.GONE;
        suggestionsContainer.setVisibility(newVisibility);
        configureSuggestionFocus();
        if (suggestionFocused) {
            binding.getRoot().post(this::focusInitialTarget);
        }
        if (oldVisibility != newVisibility) {
            binding.getRoot().post(this::fitKeyboardToScreen);
        }
    }

    private void addSuggestionHeader() {
        TextView header = new TextView(getContext());
        header.setText(R.string.keyboard_history_title);
        header.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
        header.setTextColor(getContext().getColor(R.color.text_secondary));
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setMinHeight(Math.round(22 * getContext().getResources().getDisplayMetrics().density));
        int padding = Math.round(9 * getContext().getResources().getDisplayMetrics().density);
        header.setPadding(padding, 0, padding, 0);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        params.setMargins(0, 0, 0,
                Math.round(2 * getContext().getResources().getDisplayMetrics().density));
        header.setLayoutParams(params);
        suggestionsContainer.addView(header);
    }

    private void configureFocusGraph() {
        for (int row = 0; row < ROWS; row++) {
            TvKey first = characterKeys[row][0];
            TvKey last = characterKeys[row][COLUMNS - 1];
            first.view.setNextFocusLeftId(last.view.getId());
            last.view.setNextFocusRightId(first.view.getId());
        }
        actionKeys.get(Action.LANGUAGE).view.setNextFocusLeftId(
                actionKeys.get(Action.CLEAR).view.getId());
        actionKeys.get(Action.CLEAR).view.setNextFocusRightId(
                actionKeys.get(Action.LANGUAGE).view.getId());
        actionKeys.get(Action.BACK).view.setNextFocusLeftId(
                actionKeys.get(Action.DONE).view.getId());
        actionKeys.get(Action.DONE).view.setNextFocusRightId(
                actionKeys.get(Action.BACK).view.getId());

        TvKey back = actionKeys.get(Action.BACK);
        TvKey left = actionKeys.get(Action.LEFT);
        TvKey right = actionKeys.get(Action.RIGHT);
        TvKey done = actionKeys.get(Action.DONE);
        back.view.setNextFocusDownId(characterKeys[0][2].view.getId());
        left.view.setNextFocusDownId(characterKeys[0][4].view.getId());
        right.view.setNextFocusDownId(characterKeys[0][5].view.getId());
        done.view.setNextFocusDownId(characterKeys[0][7].view.getId());
        configureSuggestionFocus();
    }

    private void configureSuggestionFocus() {
        if (characterKeys[0][0] == null) {
            return;
        }
        for (int row = 0; row < ROWS; row++) {
            characterKeys[row][0].view.setNextFocusLeftId(
                    characterKeys[row][COLUMNS - 1].view.getId());
        }
        for (int column = 0; column < COLUMNS; column++) {
            characterKeys[0][column].view.setNextFocusUpId(View.NO_ID);
        }
        if (suggestionViews.isEmpty()) {
            return;
        }
        int count = suggestionViews.size();
        for (int row = 0; row < ROWS; row++) {
            characterKeys[row][0].view.setNextFocusLeftId(
                    suggestionViews.get(Math.min(row, count - 1)).getId());
        }
        for (int index = 0; index < count; index++) {
            View view = suggestionViews.get(index);
            view.setNextFocusLeftId(view.getId());
            view.setNextFocusRightId(
                    characterKeys[Math.min(index, ROWS - 1)][0].view.getId());
            view.setNextFocusUpId(index == 0
                    ? view.getId() : suggestionViews.get(index - 1).getId());
            view.setNextFocusDownId(index + 1 < count
                    ? suggestionViews.get(index + 1).getId()
                    : characterKeys[ROWS - 1][0].view.getId());
        }
    }

    private void rebuildAndRefresh() {
        rebuildGrid();
        refreshSuggestions();
        updatePreview();
    }

    private void focusAction(Action action) {
        TvKey key = actionKeys.get(action);
        if (key != null) {
            key.view.requestFocus();
        }
    }

    private void focusInitialTarget() {
        if (!suggestionViews.isEmpty()) {
            suggestionViews.get(0).requestFocus();
        } else if (characterKeys[0][0] != null) {
            characterKeys[0][0].view.requestFocus();
        }
    }

    private void updateKeyLabels() {
        for (TvKey key : keys) {
            if (key.action != Action.CHARACTER) {
                key.view.setActivated((key.action == Action.SHIFT && (shift || caps))
                        || (key.action == Action.SYMBOLS && symbols));
                continue;
            }
            String primary = shift || caps
                    ? key.value.toUpperCase(Locale.getDefault()) : key.value;
            if (key.alternate == null) {
                key.view.setText(primary);
            } else {
                String alternate = shift || caps
                        ? key.alternate.toUpperCase(Locale.getDefault()) : key.alternate;
                SpannableString label = new SpannableString(primary + alternate);
                label.setSpan(new RelativeSizeSpan(0.4f), 1, label.length(),
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                label.setSpan(new SuperscriptSpan(), 1, label.length(),
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                key.view.setText(label);
            }
        }
    }

    private String languageLabel() {
        if (numeric) {
            return "123";
        }
        return russian ? "RU" : "EN";
    }

    private static boolean isControlKey(int keyCode) {
        return keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_ESCAPE
                || keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER
                || keyCode == KeyEvent.KEYCODE_DPAD_CENTER
                || keyCode == KeyEvent.KEYCODE_DPAD_UP || keyCode == KeyEvent.KEYCODE_DPAD_DOWN
                || keyCode == KeyEvent.KEYCODE_DPAD_LEFT || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT;
    }

    private static final class TvKey {
        final Action action;
        final String value;
        final String alternate;
        final TextView view;
        final int row;
        final int column;

        TvKey(Action action, String value, TextView view, int row, int column) {
            this.action = action;
            this.value = value;
            this.alternate = alternateFor(value);
            this.view = view;
            this.row = row;
            this.column = column;
        }

        private static String alternateFor(String value) {
            if (value.length() != 1) {
                return null;
            }
            char character = value.charAt(0);
            switch (character) {
                case '\u0433': return "\u0491";
                case '\u0435': return "\u0451";
                case '\u0448': return "\u0449";
                case '\u044C': return "\u044A";
                case '\u0456': return "\u0457";
                default: return null;
            }
        }
    }
}
