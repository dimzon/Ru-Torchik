package com.github.dimzon.rutorushka.tv.ui;

import com.github.dimzon.rutorushka.tv.data.RutorParser;
import com.github.dimzon.rutorushka.tv.data.TorrentItem;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Builds the flat Popular feed from the /top groups.
 *
 * <p>Only categories visible in the sidebar are included. The groups are merged without
 * duplicates and then sorted by torrent id descending, which is the site's newest-first
 * order. The global "last 24 hours" block has no sidebar category and is skipped so hidden
 * categories cannot leak into the feed.</p>
 */
public final class TopFeed {
    private TopFeed() {
    }

    public static List<TorrentItem> flatten(List<RutorParser.TopSection> sections,
                                            List<RutorSection> visibleSections) {
        if (sections == null || sections.isEmpty()
                || visibleSections == null || visibleSections.isEmpty()) {
            return new ArrayList<>();
        }

        Map<String, RutorParser.TopSection> bySlug = new HashMap<>();
        for (RutorParser.TopSection section : sections) {
            if (section == null || section.getSlug() == null) {
                continue;
            }
            bySlug.put(section.getSlug(), section);
        }

        Map<Long, TorrentItem> merged = new LinkedHashMap<>();
        for (RutorSection section : visibleSections) {
            String slug = section == null ? null : section.getTopSlug();
            if (slug == null) {
                continue;
            }
            RutorParser.TopSection top = bySlug.get(slug);
            if (top == null) {
                continue;
            }
            for (TorrentItem item : top.getItems()) {
                if (item == null || item.getTorrentId() <= 0) {
                    continue;
                }
                if (!merged.containsKey(item.getTorrentId())) {
                    merged.put(item.getTorrentId(), item);
                }
            }
        }

        List<TorrentItem> result = new ArrayList<>(merged.values());
        Collections.sort(result, new Comparator<TorrentItem>() {
            @Override
            public int compare(TorrentItem left, TorrentItem right) {
                long leftId = left.getTorrentId();
                long rightId = right.getTorrentId();
                if (rightId > leftId) {
                    return 1;
                }
                return rightId < leftId ? -1 : 0;
            }
        });
        return result;
    }
}
