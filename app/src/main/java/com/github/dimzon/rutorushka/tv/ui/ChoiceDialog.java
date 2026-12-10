package com.github.dimzon.rutorushka.tv.ui;

import android.content.Context;
import android.content.res.Resources;
import android.graphics.Point;
import android.graphics.Rect;
import android.os.Build;
import android.view.Display;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.LinearLayout;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatDialog;

import com.github.dimzon.rutorushka.tv.R;
import com.github.dimzon.rutorushka.tv.databinding.DialogChoiceBinding;
import com.github.dimzon.rutorushka.tv.databinding.ItemChoiceBinding;

import java.util.ArrayList;
import java.util.List;

/** Single-choice dialog that eagerly creates every row and returns its selected index. */
public final class ChoiceDialog extends AppCompatDialog {
    public interface OnChoiceSelectedListener {
        void onChoiceSelected(int index);
    }

    private static Point realScreenSize(Context context) {
        // The app theme uses windowOverscan, so display metrics may describe a larger logical
        // area than the visible window. Current window bounds are the reliable cap on API 30+.
        WindowManager manager = (WindowManager) context.getSystemService(Context.WINDOW_SERVICE);
        if (manager != null) {
            Display display = manager.getDefaultDisplay();
            Display.Mode mode = display.getMode();
            if (mode != null) {
                int width = mode.getPhysicalWidth();
                int height = mode.getPhysicalHeight();
                if (width > 0 && height > 0) {
                    return new Point(width, height);
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Rect bounds = manager.getCurrentWindowMetrics().getBounds();
                if (bounds.width() > 0 && bounds.height() > 0) {
                    return new Point(bounds.width(), bounds.height());
                }
            }
            Point size = new Point();
            display.getRealSize(size);
            if (size.x > 0 && size.y > 0) {
                return size;
            }
        }
        android.util.DisplayMetrics metrics = Resources.getSystem().getDisplayMetrics();
        return new Point(metrics.widthPixels, metrics.heightPixels);
    }

    private static int desiredDialogWidth(Context context) {
        float spatialFactor = AppearanceState.INSTANCE.getScale().getSpatialFactor();
        int width = Math.round(context.getResources().getDimensionPixelSize(
                R.dimen.choice_dialog_width) * spatialFactor);
        return Math.min(width, Math.round(realScreenSize(context).x * 0.94f));
    }

    /** Shrinks the window to the actual rows, keeping a screen-height cap for long lists. */
    private void fitHeightToChoices(DialogChoiceBinding binding) {
        if (!isShowing()) {
            return;
        }
        Window window = getWindow();
        if (window == null) {
            return;
        }
        View root = binding.getRoot();
        View scroll = binding.choiceScroll;
        if (root.getHeight() <= 0 || scroll.getHeight() <= 0) {
            root.post(() -> fitHeightToChoices(binding));
            return;
        }
        int fixedHeight = root.getHeight() - scroll.getHeight();
        int desiredHeight = fixedHeight + binding.choiceContainer.getHeight();
        int maxHeight = Math.round(realScreenSize(getContext()).y * 0.90f);
        WindowManager.LayoutParams params = window.getAttributes();
        int height = Math.min(desiredHeight, maxHeight);
        if (params.height != height) {
            params.height = height;
            window.setAttributes(params);
        }
    }

    public ChoiceDialog(@NonNull Context context, @NonNull CharSequence title,
                        @NonNull List<Object> values, int selectedIndex,
                        @NonNull OnChoiceSelectedListener listener) {
        this(context, title, values, selectedIndex, true, listener);
    }

    /**
     * @param showSelection when false, the rows act as an action menu: no radio buttons and
     *                      the first action receives focus.
     */
    public ChoiceDialog(@NonNull Context context, @NonNull CharSequence title,
                        @NonNull List<Object> values, int selectedIndex,
                        boolean showSelection,
                        @NonNull OnChoiceSelectedListener listener) {
        super(context, R.style.Theme_Rutorushka_ChoiceDialog);
        FullscreenActivity.applyColorScheme(getContext().getTheme());
        List<Object> choices = new ArrayList<>(values);

        DialogChoiceBinding binding = DialogChoiceBinding.inflate(getLayoutInflater());
        setContentView(binding.getRoot());
        binding.choiceTitle.setText(title);

        LayoutInflater inflater = LayoutInflater.from(context);
        LinearLayout container = binding.choiceContainer;
        View selectedView = null;
        for (int index = 0; index < choices.size(); index++) {
            final int choiceIndex = index;
            ItemChoiceBinding rowBinding = ItemChoiceBinding.inflate(inflater, container, false);
            View row = rowBinding.getRoot();
            boolean selected = showSelection && index == selectedIndex;
            rowBinding.choiceLabel.setText(String.valueOf(choices.get(index)));
            if (showSelection) {
                rowBinding.choiceRadio.setChecked(selected);
                row.setActivated(selected);
                row.setSelected(selected);
            } else {
                rowBinding.choiceRadio.setVisibility(View.GONE);
                if (selectedView == null) {
                    selectedView = row;
                }
            }
            row.setOnClickListener(ignored -> {
                listener.onChoiceSelected(choiceIndex);
                dismiss();
            });
            container.addView(row);
            if (selected) {
                selectedView = row;
            }
        }
        binding.choiceCancel.setOnClickListener(ignored -> dismiss());

        View focusTarget = selectedView;
        setOnShowListener(ignored -> {
            Window window = getWindow();
            if (window != null) {
                WindowManager.LayoutParams params = window.getAttributes();
                Point screen = realScreenSize(context);
                params.width = desiredDialogWidth(context);
                params.height = Math.round(screen.y * 0.90f);
                params.gravity = Gravity.CENTER;
                window.setAttributes(params);
                binding.getRoot().post(() -> fitHeightToChoices(binding));
            }
            if (focusTarget != null) {
                focusTarget.requestFocus();
                focusTarget.post(() -> binding.choiceScroll.smoothScrollTo(0,
                        Math.max(0, focusTarget.getTop()
                                - binding.choiceScroll.getHeight() / 2
                                + focusTarget.getHeight() / 2)));
            } else {
                binding.choiceCancel.requestFocus();
            }
        });
    }

    public static void show(@NonNull MainFragment fragment, int titleRes,
                            @NonNull List<Object> values, int selectedIndex,
                            @NonNull OnChoiceSelectedListener listener) {
        ChoiceDialog dialog = new ChoiceDialog(fragment.requireContext(),
                fragment.getString(titleRes), values, selectedIndex, listener);
        fragment.showTrackedDialog(dialog, null);
        UiApplier.INSTANCE.trackDialog(dialog);
        FullscreenActivity.applyFullscreen(dialog.getWindow());
    }

    /** Radio-less action list used for the rail context menu. */
    public static void showActions(@NonNull MainFragment fragment, int titleRes,
                                   @NonNull List<Object> values,
                                   @Nullable Runnable onDismiss,
                                   @NonNull OnChoiceSelectedListener listener) {
        ChoiceDialog dialog = new ChoiceDialog(fragment.requireContext(),
                fragment.getString(titleRes), values, -1, false, listener);
        fragment.showTrackedDialog(dialog, onDismiss);
        UiApplier.INSTANCE.trackDialog(dialog);
        FullscreenActivity.applyFullscreen(dialog.getWindow());
    }
}
