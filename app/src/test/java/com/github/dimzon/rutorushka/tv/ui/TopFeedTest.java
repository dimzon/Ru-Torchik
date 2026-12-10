package com.github.dimzon.rutorushka.tv.ui;

import com.github.dimzon.rutorushka.tv.data.RutorParser;
import com.github.dimzon.rutorushka.tv.data.TorrentItem;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

public class TopFeedTest {
    private static TorrentItem item(long id) {
        return new TorrentItem("Torrent " + id, "1 GB", "10", "2", id, "");
    }

    private static List<Long> ids(List<TorrentItem> items) {
        List<Long> result = new ArrayList<>();
        for (TorrentItem item : items) {
            result.add(item.getTorrentId());
        }
        return result;
    }

    @Test
    public void visibleSectionsFilterAndNewestFirst() {
        List<RutorParser.TopSection> sections = Arrays.asList(
                new RutorParser.TopSection("sport", "Sport",
                        Arrays.asList(item(3001), item(3002))),
                new RutorParser.TopSection("kino", "Kino",
                        Arrays.asList(item(2001), item(2002))),
                new RutorParser.TopSection(null, "24h",
                        Arrays.asList(item(9999))));

        List<TorrentItem> result = TopFeed.flatten(sections,
                Arrays.asList(RutorSection.KINO, RutorSection.SPORT));

        assertEquals(Arrays.asList(3002L, 3001L, 2002L, 2001L), ids(result));
    }

    @Test
    public void hiddenSectionsAreExcluded() {
        List<RutorParser.TopSection> sections = Arrays.asList(
                new RutorParser.TopSection("sport", "Sport",
                        Arrays.asList(item(3001))),
                new RutorParser.TopSection("kino", "Kino",
                        Arrays.asList(item(2001), item(2002))));

        List<TorrentItem> result = TopFeed.flatten(sections,
                Arrays.asList(RutorSection.KINO));

        assertEquals(Arrays.asList(2002L, 2001L), ids(result));
    }

    @Test
    public void duplicateIdsAreCollapsed() {
        List<RutorParser.TopSection> sections = Arrays.asList(
                new RutorParser.TopSection("sport", "Sport",
                        Arrays.asList(item(2001), item(3001))),
                new RutorParser.TopSection("kino", "Kino",
                        Arrays.asList(item(2001), item(4001))));

        List<TorrentItem> result = TopFeed.flatten(sections,
                Arrays.asList(RutorSection.KINO, RutorSection.SPORT));

        assertEquals(Arrays.asList(4001L, 3001L, 2001L), ids(result));
    }

    @Test
    public void topSlugsMapToSidebarCategories() {
        assertEquals("kino", RutorSection.KINO.getTopSlug());
        assertEquals("nauchno_popularnoe", RutorSection.NAUCHPOP.getTopSlug());
        assertEquals("multiki", RutorSection.CARTOONS.getTopSlug());
        assertNull(RutorSection.TOP.getTopSlug());
        assertNull(RutorSection.FAVORITES.getTopSlug());
    }
}
