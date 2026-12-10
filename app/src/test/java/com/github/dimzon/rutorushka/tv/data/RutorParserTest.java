package com.github.dimzon.rutorushka.tv.data;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class RutorParserTest {
    private static final String OLD_BASE = "https://rutor.info";
    private static final String SELECTED_BASE = "https://rutor.is";

    @Test
    public void routesClampPagesAndEncodeTrimmedSearchQueries() throws Exception {
        assertEquals("/browse/0/0/0/2",
                RutorParser.buildMainPath(-10, TorrentSort.SEEDERS));
        assertEquals("/browse/3/7/0/4",
                RutorParser.buildCategoryPath(3, 7, TorrentSort.LEECHERS));
        assertEquals("/browse/0/0/0/2",
                RutorParser.buildMainPath(0, null));
        assertEquals("/search/0/0/100/4/"
                        + "%D0%9C%D0%B0%D1%82%D1%80%D0%B8%D1%86%D0%B0+%2B+%D1%82%D0%B5%D1%81%D1%82",
                RutorParser.buildSearchPath(-1, "  Матрица + тест  ", TorrentSort.LEECHERS));
        assertEquals("/search/2/0/100/2/", RutorParser.buildSearchPath(2, " ", null));
        assertEquals("/browse/0/0/0/8",
                RutorParser.buildMainPath(0, TorrentSort.SIZE_DESC));
        assertEquals("/browse/0/0/0/9",
                RutorParser.buildMainPath(0, TorrentSort.SIZE_ASC));
        assertEquals("/browse/0/0/0/1",
                RutorParser.buildMainPath(0, TorrentSort.NEWEST_ASC));
        assertEquals("/search/0/0/100/8/test",
                RutorParser.buildSearchPath(0, "test", TorrentSort.SIZE_DESC));
        assertEquals("/search/0/0/100/9/test",
                RutorParser.buildSearchPath(0, "test", TorrentSort.SIZE_ASC));
        assertEquals("/search/1/7/100/2/test",
                RutorParser.buildSearchPath(1, "test", TorrentSort.SEEDERS, 7));
        assertEquals("/search/0/0/100/2/test",
                RutorParser.buildSearchPath(0, "test", TorrentSort.SEEDERS, 0));
    }

    @Test
    public void asciiHeaderValuePercentEncodesNonAsciiUrls() {
        assertEquals("https://rutor.info/torrent/1116423/kvazimodo-l%C3%A2me",
                RutorParser.asciiHeaderValue(
                        "https://rutor.info/torrent/1116423/kvazimodo-l\u00e2me"));
        assertEquals("https://rutor.info/browse/0/0/0/2",
                RutorParser.asciiHeaderValue(" https://rutor.info/browse/0/0/0/2 "));
        assertNull(RutorParser.asciiHeaderValue(null));
        assertNull(RutorParser.asciiHeaderValue("   "));
    }

    @Test
    public void listFixtureParsesRowsAndNormalizesToSelectedHost() throws Exception {
        Document document = Jsoup.parse(readFixture("list_page.html"),
                OLD_BASE + "/browse/0/0/0/2");
        List<TorrentItem> items = RutorParser.parseList(document, SELECTED_BASE);

        assertEquals(3, items.size());
        TorrentItem first = items.get(0);
        assertEquals("Fixture Movie One", first.getTitle());
        assertEquals("1.5 GB", first.getSize());
        assertEquals("42", first.getSeeds());
        assertEquals("7", first.getLeechers());
        assertEquals(1001, first.getTorrentId());

        TorrentItem second = items.get(1);
        assertEquals("Fixture Series Two", second.getTitle());
        assertEquals("800 MB", second.getSize());
        assertEquals(1002, second.getTorrentId());

        TorrentItem third = items.get(2);
        assertEquals("0", third.getSeeds());
        assertEquals("0", third.getLeechers());
        assertEquals(1003, third.getTorrentId());
    }

    @Test
    public void topFixtureGroupsRowsBySlugAndCapsSections() throws Exception {
        Document document = Jsoup.parse(readFixture("top_page.html"), OLD_BASE + "/top");
        List<RutorParser.TopSection> sections = RutorParser.parseTopSections(
                document, SELECTED_BASE);

        assertEquals(3, sections.size());
        assertNull(sections.get(0).getSlug());
        assertEquals(2, sections.get(0).getItems().size());

        RutorParser.TopSection kino = sections.get(1);
        assertEquals("kino", kino.getSlug());
        assertEquals(10, kino.getItems().size());
        assertEquals(2001, kino.getItems().get(0).getTorrentId());
        assertEquals(2010, kino.getItems().get(9).getTorrentId());
        assertEquals("1.1 GB", kino.getItems().get(0).getSize());

        RutorParser.TopSection sport = sections.get(2);
        assertEquals("sport", sport.getSlug());
        assertEquals(3, sport.getItems().size());
        assertEquals(3001, sport.getItems().get(0).getTorrentId());
        assertEquals(3003, sport.getItems().get(2).getTorrentId());
    }

    @Test
    public void topPageWithoutTorrentSectionsReturnsEmpty() {
        Document noTable = Jsoup.parse(
                "<div id='index'><h2>No table</h2></div>", SELECTED_BASE + "/top");
        assertTrue(RutorParser.parseTopSections(noTable, SELECTED_BASE).isEmpty());

        Document noIndex = Jsoup.parse(
                "<table><tr class='gai'><td>x</td></tr></table>", SELECTED_BASE + "/top");
        assertTrue(RutorParser.parseTopSections(noIndex, SELECTED_BASE).isEmpty());
    }

    @Test
    public void detailFixtureParsesCleanDescriptionAndMetadata() throws Exception {
        Document document = Jsoup.parse(readFixture("details_page.html"),
                OLD_BASE + "/torrent/1000");
        TorrentDetails details = RutorParser.parseDetails(document, SELECTED_BASE,
                SELECTED_BASE + "/torrent/1000");

        assertEquals("Fixture Movie: Revised Cut", details.getTitle());
        assertEquals("https://posters.example.test/fixture-movie.jpg", details.getPosterUrl());
        assertEquals("magnet:?xt=urn:btih:0123456789abcdef&dn=Fixture+Movie",
                details.getMagnetUrl());
        assertEquals("8.7 из 10, 123 голоса", details.getRating());
        assertEquals("42", details.getSeeds());
        assertEquals("7", details.getLeechers());
        assertEquals("1.5 GB", details.getSize());
        assertEquals("31.08.2024 16:43", details.getAdded());
        assertEquals("https://kinopoisk.ru/rating/series/301.gif",
                details.getKinopoiskBadgeUrl());
        assertEquals("https://st.kp.yandex.net/images/film_iphone/iphone360_301.jpg",
                details.getKinopoiskPosterUrl());

        String description = details.getDescription();
        assertTrue(description.contains("<p>Описание <b>фильма</b>"));
        assertFalse(description.contains("<script"));
        assertFalse(description.contains("<style"));
        assertFalse(description.contains("<textarea"));
        assertFalse(description.contains("hidewrap"));
        assertFalse(description.contains("<img"));
        assertFalse(description.contains("hidden fixture"));
        assertFalse(description.contains("textarea fixture"));
        assertEquals(1, countOccurrences(description, "Релиз"));
        assertTrue(description.contains("Релиз от: Test Studio"));

        assertEquals(2, details.getRelatedTorrents().size());
        assertEquals("Related Fixture Four", details.getRelatedTorrents().get(0).getTitle());
        assertEquals(1004, details.getRelatedTorrents().get(0).getTorrentId());
        assertEquals(1005, details.getRelatedTorrents().get(1).getTorrentId());

        assertEquals(2, details.getComments().size());
        TorrentComment first = details.getComments().get(0);
        assertEquals("FixtureAuthor", first.getAuthor());
        assertEquals("04.12.2026 00:56", first.getDate());
        assertEquals("Оценил на: 2", first.getRating());
        assertEquals("Первый комментарий с разметкой.\nВторая строка.", first.getText());
        TorrentComment second = details.getComments().get(1);
        assertEquals("SecondAuthor", second.getAuthor());
        assertEquals("29.11.2026 14:02", second.getDate());
        assertEquals("", second.getRating());
        assertFalse(second.getText().contains("<font"));
        assertFalse(second.getText().contains("color"));
        assertTrue(second.getText().contains("Крашеный комментарий без оценки."));
    }

    @Test
    public void pageWithoutCommentsYieldsEmptyCommentList() throws Exception {
        Document document = Jsoup.parse(readFixture("details_page_minimal.html"),
                OLD_BASE + "/torrent/1000");
        TorrentDetails details = RutorParser.parseDetails(document, SELECTED_BASE,
                SELECTED_BASE + "/torrent/1000");
        assertTrue(details.getComments().isEmpty());

        Document noComments = Jsoup.parse("<h1>Title</h1>", SELECTED_BASE);
        TorrentDetails noCommentDetails = RutorParser.parseDetails(noComments,
                SELECTED_BASE, SELECTED_BASE + "/torrent/55");
        assertTrue(noCommentDetails.getComments().isEmpty());
    }

    @Test
    public void addedDateAcceptsSingleDigitHour() {
        Document document = Jsoup.parse("<table id='details'><tr>"
                + "<td class='header'>Добавлен</td>"
                + "<td>01-12-2026 3:02:34  (0 минут назад)</td></tr></table>",
                SELECTED_BASE);
        TorrentDetails details = RutorParser.parseDetails(document, SELECTED_BASE,
                SELECTED_BASE + "/torrent/99");
        assertEquals("01.12.2026 03:02", details.getAdded());
    }

    @Test
    public void missingDescriptionUsesFallbackAndRawRatingIsTrimmed() {
        Document document = Jsoup.parse("<h1>Only title</h1>"
                + "<table id='details'><tr><td></td></tr>"
                + "<tr><td class='header'>Оценка</td>"
                + "<td> 7.5 </td></tr></table>", SELECTED_BASE);
        TorrentDetails details = RutorParser.parseDetails(document, SELECTED_BASE,
                SELECTED_BASE + "/torrent/77");
        assertEquals("Only title", details.getTitle());
        assertEquals("", details.getDescription());
        assertEquals("7.5", details.getRating());
        assertTrue(details.getRelatedTorrents().isEmpty());
    }

    @Test
    public void detailsWithoutPeerAndSizeRowsStayEmpty() throws Exception {
        Document document = Jsoup.parse(readFixture("details_page_minimal.html"),
                OLD_BASE + "/torrent/1000");
        TorrentDetails details = RutorParser.parseDetails(document, SELECTED_BASE,
                SELECTED_BASE + "/torrent/1000");
        assertEquals("", details.getSize());
        assertEquals("", details.getAdded());
        assertEquals("", details.getSeeds());
        assertEquals("", details.getLeechers());
    }

    @Test
    public void kinopoiskPosterCanBeDerivedFromBadge() {
        Document document = Jsoup.parse("<img src='https://kinopoisk.ru/rating/film/987.gif'>",
                SELECTED_BASE);
        TorrentDetails details = RutorParser.parseDetails(document, SELECTED_BASE,
                SELECTED_BASE + "/torrent/88");
        assertEquals("https://st.kp.yandex.net/images/film_iphone/iphone360_987.jpg",
                details.getKinopoiskPosterUrl());
        assertEquals("", RutorParser.kinopoiskPosterUrl("https://example.test/name/12"));
    }

    @Test
    public void urlNormalizationHandlesRelativeProtocolRelativeAndAbsoluteUrls() {
        assertEquals("https://cdn.example.test/poster.jpg",
                RutorParser.normalizeHttpUrl("//cdn.example.test/poster.jpg", SELECTED_BASE));
        assertEquals(SELECTED_BASE + "/torrent/12?x=1",
                RutorParser.normalizeHttpUrl("/torrent/12?x=1", SELECTED_BASE + "/"));
        assertEquals("http://images.example.test/poster.jpg",
                RutorParser.normalizeHttpUrl("http://images.example.test/poster.jpg", SELECTED_BASE));
        assertEquals("", RutorParser.normalizeHttpUrl("images/poster.jpg", SELECTED_BASE));
        assertEquals("http://cdn.example.test/poster.jpg",
                RutorParser.normalizeHttpUrl("//cdn.example.test/poster.jpg",
                        "http://rutor.info"));
        assertEquals("", RutorParser.normalizeHttpUrl(null, SELECTED_BASE));
    }

    @Test
    public void detailUrlRewritePreservesPathAndQueryButChangesHost() throws Exception {
        assertEquals(SELECTED_BASE + "/torrent/123?q=a%20b",
                RutorParser.rewriteToDirectBase(OLD_BASE + "/torrent/123?q=a%20b#fragment",
                        SELECTED_BASE));
        assertEquals(SELECTED_BASE + "/torrent/456",
                RutorParser.rewriteToDirectBase("/torrent/456", SELECTED_BASE));
        assertTrue(RutorParser.isValidDetailUrl("/torrent/123?x=1"));
        assertFalse(RutorParser.isValidDetailUrl("/torrent/not-numeric"));
        assertFalse(RutorParser.isValidDetailUrl("/movie/123"));
    }

    @Test(expected = IOException.class)
    public void invalidDetailUrlFailsBeforeAnyNetworkAccess() throws Exception {
        new RutorParser().getDetails("/not-a-torrent/123");
    }

    @Test
    public void preferredMirrorIsTriedFirstWithoutDroppingFallbacks() {
        List<String> bases = Arrays.asList("https://rutor.info", "http://rutor.info",
                "https://rutor.is", "http://rutor.is", "http://rutor.lib", "http://6tor.org");
        NetworkSettings.Config config = new NetworkSettings.Builder()
                .preferredMirror("http://rutor.is")
                .build();
        List<String> ordered = RutorParser.orderedDirectBases(config, bases);

        assertEquals(bases.size(), ordered.size());
        assertEquals("http://rutor.is", ordered.get(0));
        assertTrue(ordered.contains("https://rutor.info"));
        assertTrue(ordered.stream().anyMatch(url -> url.contains("rutor.lib")));
        assertTrue(ordered.stream().anyMatch(url -> url.contains("6tor.org")));
        assertEquals(bases, RutorParser.orderedDirectBases(NetworkSettings.defaults(), bases));
    }

    @Test
    public void selectedBaseUrlDoesNotBlockOnSourceProbe() throws Exception {
        java.lang.reflect.Field lockField = RutorParser.class
                .getDeclaredField("DIRECT_SOURCE_LOCK");
        lockField.setAccessible(true);
        Object lock = lockField.get(null);
        final String[] result = new String[1];
        synchronized (lock) {
            Thread reader = new Thread(() -> result[0] = RutorParser.getSelectedBaseUrl());
            reader.start();
            reader.join(1000);
            assertFalse("getSelectedBaseUrl must not wait for the probe lock",
                    reader.isAlive());
        }
        assertTrue(result[0] != null);
    }

    @Test
    public void confirmedSourceWaitsForHigherPriorityProbes() {
        assertEquals(-1, RutorParser.firstConfirmedSuccess(new Boolean[]{null, true}));
        assertEquals(1, RutorParser.firstConfirmedSuccess(new Boolean[]{false, true}));
        assertEquals(0, RutorParser.firstConfirmedSuccess(new Boolean[]{true, null}));
        assertEquals(-1, RutorParser.firstConfirmedSuccess(new Boolean[]{false, false}));
        assertEquals(2, RutorParser.firstAnySuccess(new Boolean[]{null, false, true}));
    }

    @Test
    public void catalogProbeSelectorRequiresTorrentRows() {
        assertTrue(RutorParser.isRutorCatalogDocument(Jsoup.parse(
                "<table><tr class='tum'><td><a href='/torrent/1'>Item</a></td></tr></table>")));
        assertFalse(RutorParser.isRutorCatalogDocument(Jsoup.parse(
                "<table><tr class='gai'><td><a href='/browse/1'>Category</a></td></tr></table>")));
    }

    @Test
    public void descriptionSanitizerRemovesRemoteColorsAndBackgrounds() {
        String html = "<p style=\"color:#000;background-color:#fff;font-family:Arial;"
                + "text-align:center\">Текст <b>жирный</b> "
                + "<a href=\"https://rutor.info/torrent/1\">ссылка</a></p>"
                + "<font color=\"#fff\" face=\"Arial\">шрифт</font>"
                + "<table bgcolor=\"#fff\"><tr><td style=\"background:#fff;color:black\">"
                + "ячейка</td></tr></table>";

        String sanitized = RutorParser.sanitizeDescriptionHtml(html);

        assertFalse(sanitized.contains("color"));
        assertFalse(sanitized.contains("background"));
        assertFalse(sanitized.contains("font-family"));
        assertFalse(sanitized.contains("<font"));
        assertTrue(sanitized.contains("text-align:center"));
        assertTrue(sanitized.contains("<b>жирный</b>"));
        assertFalse(sanitized.contains("<a"));
        assertFalse(sanitized.contains("href="));
        assertTrue(sanitized.contains("ссылка"));
        assertTrue(sanitized.contains("Текст"));
        assertTrue(sanitized.contains("ячейка"));
    }

    @Test
    public void mergedSearchResultsAreSortedBySelectedCriterion() {
        TorrentItem small = new TorrentItem("small", "16.82 MB", "1", "2", 1, "");
        TorrentItem big = new TorrentItem("big", "1.45 GB", "20", "3", 2, "");
        TorrentItem medium = new TorrentItem("medium", "745.37 MB", "10", "4", 3, "");
        List<TorrentItem> items = new ArrayList<>();
        items.add(small);
        items.add(big);
        items.add(medium);

        RutorParser.sortItems(items, TorrentSort.SIZE_ASC);
        assertEquals("small", items.get(0).getTitle());
        assertEquals("medium", items.get(1).getTitle());
        assertEquals("big", items.get(2).getTitle());

        RutorParser.sortItems(items, TorrentSort.SEEDERS);
        assertEquals("big", items.get(0).getTitle());
        assertEquals("medium", items.get(1).getTitle());
        assertEquals("small", items.get(2).getTitle());

        RutorParser.sortItems(items, TorrentSort.NEWEST_DESC);
        assertEquals("medium", items.get(0).getTitle());
    }

    @Test
    public void commentsArePlainTextAndDeduplicated() {
        String row = "<tr class='c_h'><td>user</td><td>01.12.2026 10:00</td>"
                + "<td>Оценил на: 10</td></tr>"
                + "<tr><td class='c_t'>первая<br>вторая <b>жирный</b></td></tr>";
        List<TorrentComment> comments = RutorParser.parseComments(
                Jsoup.parse("<table>" + row + row + "</table>"));

        assertEquals(1, comments.size());
        assertEquals("первая\nвторая жирный", comments.get(0).getText());
    }

    private static String readFixture(String name) throws IOException {
        InputStream input = RutorParserTest.class.getClassLoader().getResourceAsStream(name);
        if (input == null) {
            throw new IOException("Missing fixture: " + name);
        }
        try {
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            int read;
            while ((read = input.read(buffer)) != -1) {
                output.write(buffer, 0, read);
            }
            return new String(output.toByteArray(), StandardCharsets.UTF_8);
        } finally {
            input.close();
        }
    }

    private static int countOccurrences(String value, String needle) {
        int count = 0;
        int offset = 0;
        while ((offset = value.indexOf(needle, offset)) != -1) {
            count++;
            offset += needle.length();
        }
        return count;
    }
}
