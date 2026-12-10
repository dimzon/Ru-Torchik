package com.github.dimzon.rutorushka.tv.ui;

import android.content.Context;
import android.content.SharedPreferences;

import androidx.annotation.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** Persisted sidebar section order and visibility. Settings always stays last. */
public final class SectionState {
    private static final String PREFS_UI = "main_ui";
    private static final String PREF_ORDER = "section_order";
    private static final String PREF_HIDDEN = "section_hidden";
    private static final String PREF_REMEMBER_LAST = "remember_last_section";
    private static final String PREF_LAST_SECTION = "last_section";

    private final SharedPreferences preferences;
    private final List<RutorSection> order = new ArrayList<>();
    private final Set<RutorSection> hidden = new LinkedHashSet<>();
    @Nullable
    private List<RutorSection> orderBeforeMove;

    public SectionState(Context context) {
        preferences = context.getSharedPreferences(PREFS_UI, Context.MODE_PRIVATE);
        loadOrder();
        loadHidden();
    }

    public List<RutorSection> visibleSections() {
        List<RutorSection> result = new ArrayList<>();
        for (RutorSection section : order) {
            if (!isHidden(section)) {
                result.add(section);
            }
        }
        return result;
    }

    boolean isHidden(RutorSection section) {
        return hidden.contains(section);
    }

    boolean hasHiddenSections() {
        return !hidden.isEmpty();
    }

    boolean canHide(RutorSection section) {
        return section.getCategoryId() != null;
    }

    boolean canMoveUp(RutorSection section) {
        return section != RutorSection.SETTINGS && visibleIndex(section) > 0;
    }

    boolean canMoveDown(RutorSection section) {
        List<RutorSection> visible = visibleSections();
        int index = visible.indexOf(section);
        return section != RutorSection.SETTINGS
                && index >= 0
                && index < visible.size() - 1
                && visible.get(index + 1) != RutorSection.SETTINGS;
    }

    boolean hide(RutorSection section) {
        if (!canHide(section) || !hidden.add(section)) {
            return false;
        }
        persistHidden();
        return true;
    }

    boolean restoreHidden() {
        if (hidden.isEmpty()) {
            return false;
        }
        hidden.clear();
        persistHidden();
        return true;
    }

    public boolean remembersLastSection() {
        return preferences.getBoolean(PREF_REMEMBER_LAST, false);
    }

    public void setRememberLastSection(boolean remember) {
        preferences.edit().putBoolean(PREF_REMEMBER_LAST, remember).apply();
    }

    @Nullable
    public RutorSection lastSection() {
        return byName(preferences.getString(PREF_LAST_SECTION, ""));
    }

    /** Remembers the last content section; search and settings are not valid start tabs. */
    public void setLastSection(@Nullable RutorSection section) {
        if (section == null || section.isSearch() || section == RutorSection.SETTINGS) {
            return;
        }
        preferences.edit().putString(PREF_LAST_SECTION, section.name()).apply();
    }

    /** Starts a reorder session; changes are only persisted by {@link #commitMove()}. */
    void beginMove() {
        orderBeforeMove = new ArrayList<>(order);
    }

    /** Swaps the section with the nearest visible neighbour without persisting. */
    boolean move(RutorSection section, int direction) {
        if (section == RutorSection.SETTINGS) {
            return false;
        }
        List<RutorSection> visible = visibleSections();
        int visibleIndex = visible.indexOf(section);
        int neighbourIndex = visibleIndex + direction;
        if (visibleIndex < 0 || neighbourIndex < 0 || neighbourIndex >= visible.size()) {
            return false;
        }
        RutorSection neighbour = visible.get(neighbourIndex);
        if (neighbour == RutorSection.SETTINGS) {
            return false;
        }
        int from = order.indexOf(section);
        int to = order.indexOf(neighbour);
        if (from < 0 || to < 0) {
            return false;
        }
        order.set(from, neighbour);
        order.set(to, section);
        return true;
    }

    void commitMove() {
        orderBeforeMove = null;
        persistOrder();
    }

    /** Restores the order captured by {@link #beginMove()} and returns the visible list. */
    List<RutorSection> cancelMove() {
        if (orderBeforeMove != null) {
            order.clear();
            order.addAll(orderBeforeMove);
            orderBeforeMove = null;
        }
        return visibleSections();
    }

    private int visibleIndex(RutorSection section) {
        return visibleSections().indexOf(section);
    }

    private void loadOrder() {
        order.clear();
        String saved = preferences.getString(PREF_ORDER, "");
        for (String name : saved.split(",")) {
            RutorSection section = byName(name.trim());
            if (section != null && section != RutorSection.SETTINGS && !order.contains(section)) {
                order.add(section);
            }
        }
        for (RutorSection section : RutorSection.values()) {
            if (section == RutorSection.SETTINGS || section == RutorSection.HISTORY
                    || order.contains(section)) {
                continue;
            }
            if (section == RutorSection.TOP) {
                int favoritesIndex = order.indexOf(RutorSection.FAVORITES);
                order.add(favoritesIndex >= 0 ? favoritesIndex + 1 : 0, section);
                continue;
            }
            int historyIndex = order.indexOf(RutorSection.HISTORY);
            if (historyIndex < 0) {
                order.add(section);
            } else {
                order.add(historyIndex, section);
            }
        }
        if (!order.contains(RutorSection.HISTORY)) {
            order.add(RutorSection.HISTORY);
        }
        order.add(RutorSection.SETTINGS);
        persistOrder();
    }

    private void loadHidden() {
        hidden.clear();
        String saved = preferences.getString(PREF_HIDDEN, "");
        for (String name : saved.split(",")) {
            RutorSection section = byName(name.trim());
            if (section != null && canHide(section)) {
                hidden.add(section);
            }
        }
    }

    private void persistOrder() {
        preferences.edit().putString(PREF_ORDER, join(order)).apply();
    }

    private void persistHidden() {
        preferences.edit().putString(PREF_HIDDEN, join(hidden)).apply();
    }

    private static String join(Iterable<RutorSection> sections) {
        StringBuilder builder = new StringBuilder();
        for (RutorSection section : sections) {
            if (builder.length() > 0) {
                builder.append(',');
            }
            builder.append(section.name());
        }
        return builder.toString();
    }

    @Nullable
    private static RutorSection byName(String name) {
        for (RutorSection section : RutorSection.values()) {
            if (section.name().equals(name)) {
                return section;
            }
        }
        return null;
    }
}
