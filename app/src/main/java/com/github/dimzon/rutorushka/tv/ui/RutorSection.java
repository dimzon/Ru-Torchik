package com.github.dimzon.rutorushka.tv.ui;

import androidx.annotation.Nullable;

import com.github.dimzon.rutorushka.tv.R;

public enum RutorSection {
    SEARCH(R.string.category_search, null, true, false, false),
    FAVORITES(R.string.category_favorites, null, false, true, false),
    TOP(R.string.category_top, null, false, false, false),
    KINO(R.string.category_kino, 1, false, false, false),
    NASHE_KINO(R.string.category_nashe_kino, 5, false, false, false),
    NAUCHPOP(R.string.category_nauchpop, 12, false, false, false),
    SERIALI(R.string.category_seriali, 4, false, false, false),
    NASHI_SERIALI(R.string.category_nashi_seriali, 16, false, false, false),
    TV(R.string.category_tv, 6, false, false, false),
    CARTOONS(R.string.category_cartoons, 7, false, false, false),
    ANIME(R.string.category_anime, 10, false, false, false),
    INOSTRANNOE(R.string.category_inostrannoe, 17, false, false, false),
    SPORT(R.string.category_sport, 13, false, false, false),
    JUMOR(R.string.category_jumor, 15, false, false, false),
    HISTORY(R.string.category_watch_history, null, false, false, true),
    SETTINGS(R.string.settings_button, null, false, false, false);

    private final int labelRes;
    private final Integer categoryId;
    private final boolean search;
    private final boolean favorites;
    private final boolean history;

    RutorSection(int labelRes, Integer categoryId, boolean search,
                 boolean favorites, boolean history) {
        this.labelRes = labelRes;
        this.categoryId = categoryId;
        this.search = search;
        this.favorites = favorites;
        this.history = history;
    }

    public int getLabelRes() {
        return labelRes;
    }

    @Nullable
    public Integer getCategoryId() {
        return categoryId;
    }

    public boolean isSearch() {
        return search;
    }

    public boolean isFavorites() {
        return favorites;
    }

    public boolean isHistory() {
        return history;
    }

    public boolean isTop() {
        return this == TOP;
    }

    /** Route of the same category on the /top page, or null when /top has no such block. */
    @Nullable
    public String getTopSlug() {
        switch (this) {
            case KINO:
                return "kino";
            case NASHE_KINO:
                return "nashe_kino";
            case NAUCHPOP:
                return "nauchno_popularnoe";
            case SERIALI:
                return "seriali";
            case NASHI_SERIALI:
                return "nashi_seriali";
            case TV:
                return "tv";
            case CARTOONS:
                return "multiki";
            case ANIME:
                return "anime";
            case INOSTRANNOE:
                return "inostrannoe";
            case SPORT:
                return "sport";
            case JUMOR:
                return "jumor";
            default:
                return null;
        }
    }

    public static RutorSection fromString(@Nullable String value) {
        if (value != null) {
            for (RutorSection section : values()) {
                if (section.name().equals(value)) {
                    return section;
                }
            }
        }
        return KINO;
    }
}
