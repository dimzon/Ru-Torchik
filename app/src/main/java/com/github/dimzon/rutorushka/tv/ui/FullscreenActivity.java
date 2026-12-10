package com.github.dimzon.rutorushka.tv.ui;

import android.content.res.Resources;
import android.os.Build;
import android.os.Bundle;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;

import com.github.dimzon.rutorushka.tv.R;

/** Shared TV fullscreen and scrcpy/keyboard back-key behavior. */
public abstract class FullscreenActivity extends AppCompatActivity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        applyColorScheme();
        super.onCreate(savedInstanceState);
        applyFullscreen(getWindow());
    }

    private void applyColorScheme() {
        applyColorScheme(getTheme());
    }

    /**
     * Applies the active accent/OLED overlays to any theme. Dialog themes are created from a
     * static style and therefore do not inherit the overlays already applied to the activity.
     */
    static void applyColorScheme(Resources.Theme theme) {
        AppearanceState.ColorScheme scheme = AppearanceState.INSTANCE.getColorScheme();
        if (scheme.getAccentOverlayRes() != 0) {
            theme.applyStyle(scheme.getAccentOverlayRes(), true);
        }
        // OLED применяет фон последним: его чёрный должен победить фоны схемы.
        if (scheme.isOled()) {
            theme.applyStyle(R.style.ThemeOverlay_Rutorushka_Oled, true);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        applyFullscreen(getWindow());
        UiApplier.INSTANCE.refreshAll();
    }

    @Override
    protected void onPostCreate(Bundle savedInstanceState) {
        super.onPostCreate(savedInstanceState);
        installAppearanceContent();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            applyFullscreen(getWindow());
            UiApplier.INSTANCE.refreshAll();
        }
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event == null || event.getKeyCode() != KeyEvent.KEYCODE_ESCAPE) {
            return super.dispatchKeyEvent(event);
        }
        if (event.getAction() == KeyEvent.ACTION_UP) {
            getOnBackPressedDispatcher().onBackPressed();
        }
        return true;
    }

    @Override
    public void setContentView(int layoutResID) {
        super.setContentView(layoutResID);
        installAppearanceContent();
    }

    @Override
    public void setContentView(View view) {
        super.setContentView(view);
        installAppearanceContent();
    }

    @Override
    public void setContentView(View view, ViewGroup.LayoutParams params) {
        super.setContentView(view, params);
        installAppearanceContent();
    }

    private void installAppearanceContent() {
        ViewGroup content = findViewById(android.R.id.content);
        if (content == null || content.getChildCount() == 0) {
            return;
        }
        View root = content.getChildAt(0);
        UiApplier.INSTANCE.bind(root);
        root.post(UiApplier.INSTANCE::refreshAll);
    }

    /** Applies sticky immersive mode to an activity or dialog window. */
    public static void applyFullscreen(Window window) {
        if (window == null) {
            return;
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
        window.clearFlags(WindowManager.LayoutParams.FLAG_FORCE_NOT_FULLSCREEN);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false);
            final View decorView = window.getDecorView();
            decorView.post(() -> {
                WindowInsetsController controller = window.getInsetsController();
                if (controller != null) {
                    controller.hide(WindowInsets.Type.systemBars());
                    controller.setSystemBarsBehavior(
                            WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                }
            });
        } else {
            int flags = View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY;
            window.getDecorView().setSystemUiVisibility(flags);
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            window.setStatusBarColor(android.graphics.Color.TRANSPARENT);
            window.setNavigationBarColor(android.graphics.Color.TRANSPARENT);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.getAttributes().layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        }
    }

}
