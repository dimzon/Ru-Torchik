package com.github.dimzon.rutorushka.tv.data;

import android.util.Log;

import androidx.annotation.Nullable;

import com.github.dimzon.rutorushka.tv.R;
import com.github.dimzon.rutorushka.tv.utils.Constants;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Attribute;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.select.Elements;

import okhttp3.Call;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

import java.io.IOException;
import java.io.InputStream;
import java.io.UnsupportedEncodingException;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Direct-only Rutor HTTP client and HTML parser. */
public class RutorParser {
    private static final String TAG = "RutorushkaParser";
    private static final String FALLBACK_BASE_URL = Constants.DEFAULT_BASE_URL;
    private static final int TOP_SECTION_LIMIT = 10;
    private static final Object DIRECT_SOURCE_LOCK = new Object();
    private static final ExecutorService PROBE_EXECUTOR =
            Executors.newCachedThreadPool(runnable -> {
                Thread thread = new Thread(runnable, "rutor-mirror-probe");
                thread.setDaemon(true);
                return thread;
            });
    private static final AtomicReference<SelectedSource> SELECTED_SOURCE = new AtomicReference<>();

    private static final Pattern DETAIL_ID_PATTERN = Pattern.compile("/torrent/(\\d+)");
    private static final Pattern RATING_PATTERN = Pattern.compile(
            "^\\s*([0-9.,]+\\s+из\\s+10)\\s*\\(\\s*(\\d+\\s+(?:голосов|голоса|голос))",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern READABLE_SIZE_PATTERN = Pattern.compile(
            "^(.+)\\s*\\(\\d+\\s+[Bb]ytes\\)$");
    private static final Pattern ADDED_DATE_PATTERN = Pattern.compile(
            "(\\d{2})-(\\d{2})-(\\d{4})\\s+(\\d{1,2}):(\\d{2})");
    private static final Pattern RELEASE_LINE_PATTERN = Pattern.compile(
            "(^|<br\\s*/?>)(.*?)(?=<br\\s*/?>|$)",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern EMPTY_RELEASE_CREDIT_PATTERN = Pattern.compile(
            "^Релиз\\s+(?:от|группы)\\s*:\\s*$", Pattern.CASE_INSENSITIVE);
    private static final Pattern KINOPOISK_POSTER_PATTERN = Pattern.compile(
            "(?:film|series|rating)/(\\d+)", Pattern.CASE_INSENSITIVE);
    private static final String KINOPOISK_POSTER_PREFIX =
            "https://st.kp.yandex.net/images/film_iphone/iphone360_";

    public RutorParser() {
    }

    /** IOException carrying a localization kind; the UI resolves the text via resources. */
    public static class RutorException extends IOException {
        public enum Kind {
            LOAD_LIST(R.string.error_load_list),
            LOAD_CATEGORY(R.string.error_load_category),
            SEARCH(R.string.error_search),
            DETAILS(R.string.error_load_details),
            INVALID_LINK(R.string.error_invalid_link),
            EMPTY_RESPONSE(R.string.error_empty_response);

            public final int messageRes;

            Kind(int messageRes) {
                this.messageRes = messageRes;
            }
        }

        /** Raw non-localized cause detail (may be empty); composed into the UI message. */
        public final String detailMessage;
        public final Kind kind;

        public RutorException(Kind kind, String detailMessage) {
            this(kind, detailMessage, null);
        }

        public RutorException(Kind kind, String detailMessage, Throwable cause) {
            super(detailMessage == null || detailMessage.isEmpty()
                    ? kind.name() : detailMessage, cause);
            this.kind = kind;
            this.detailMessage = detailMessage == null ? "" : detailMessage;
        }
    }

    public List<TorrentItem> getMainList() throws IOException {
        return getMainList(0, TorrentSort.SEEDERS);
    }

    public List<TorrentItem> getMainList(int page) throws IOException {
        return getMainList(page, TorrentSort.SEEDERS);
    }

    public List<TorrentItem> getMainList(int page, TorrentSort sort) throws IOException {
        return loadList(buildMainPath(page, sort), RutorException.Kind.LOAD_LIST);
    }

    public List<TorrentItem> getCategoryList(int categoryId) throws IOException {
        return getCategoryList(0, categoryId, TorrentSort.SEEDERS);
    }

    public List<TorrentItem> getCategoryList(int page, int categoryId, TorrentSort sort)
            throws IOException {
        return loadList(buildCategoryPath(page, categoryId, sort),
                RutorException.Kind.LOAD_CATEGORY);
    }

    /** Loads the /top page grouped by its category headings. */
    public List<TopSection> getTopSections() throws IOException {
        return loadTopSections();
    }

    public List<TorrentItem> searchTorrents(String query) throws IOException {
        return searchTorrents(query, 0, TorrentSort.SEEDERS);
    }

    public List<TorrentItem> searchTorrents(String query, int page, TorrentSort sort)
            throws IOException {
        return searchTorrents(query, page, sort, 0);
    }

    /** Searches inside one category; categoryId 0 means all categories. */
    public List<TorrentItem> searchTorrents(String query, int page, TorrentSort sort,
                                            int categoryId) throws IOException {
        return loadList(buildSearchPath(page, query, sort, categoryId),
                RutorException.Kind.SEARCH);
    }

    /** Searches every requested category and merges the results without duplicates.
     *  An empty list means no categories are enabled, so search stays unrestricted. */
    public List<TorrentItem> searchTorrents(String query, int page, TorrentSort sort,
                                            List<Integer> categoryIds) throws IOException {
        if (categoryIds == null || categoryIds.isEmpty()) {
            return searchTorrents(query, page, sort, 0);
        }
        List<Future<List<TorrentItem>>> futures = new ArrayList<>();
        for (final Integer id : categoryIds) {
            final int categoryId = id == null ? 0 : id;
            futures.add(PROBE_EXECUTOR.submit(() ->
                    new RutorParser().searchTorrents(query, page, sort, categoryId)));
        }
        List<TorrentItem> merged = new ArrayList<>();
        Set<Long> seen = new LinkedHashSet<>();
        IOException firstError = null;
        for (Future<List<TorrentItem>> future : futures) {
            try {
                for (TorrentItem item : future.get()) {
                    if (item.getTorrentId() > 0 && seen.add(item.getTorrentId())) {
                        merged.add(item);
                    }
                }
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new IOException(exception);
            } catch (ExecutionException exception) {
                Throwable cause = exception.getCause();
                if (firstError == null) {
                    firstError = cause instanceof IOException
                            ? (IOException) cause : new IOException(cause);
                }
            }
        }
        if (merged.isEmpty() && firstError != null) {
            throw firstError;
        }
        sortItems(merged, sort);
        return merged;
    }

    public TorrentDetails getDetails(String detailUrl) throws IOException {
        if (!isValidDetailUrl(detailUrl)) {
            throw new RutorException(RutorException.Kind.INVALID_LINK, "");
        }

        IOException lastError = null;
        Set<SelectedSource> attempted = new HashSet<>();
        SelectedSource source;
        while ((source = resolveSource(attempted)) != null) {
            String baseUrl = source.baseUrl;
            try {
                String directUrl = rewriteToDirectBase(detailUrl, baseUrl);
                Document document = connect(source, directUrl, Constants.DIRECT_TIMEOUT_MS);
                return parseDetails(document, baseUrl, directUrl);
            } catch (Exception exception) {
                lastError = asIOException(exception);
                attempted.add(source);
                SELECTED_SOURCE.compareAndSet(source, null);
            }
        }
        throw unavailable(lastError, RutorException.Kind.DETAILS);
    }

    public TorrentDetails getDetails(long torrentId) throws IOException {
        if (torrentId <= 0) {
            throw new RutorException(RutorException.Kind.INVALID_LINK, "");
        }
        return getDetails(TorrentJsonCodec.buildDetailUrl(torrentId, getSelectedBaseUrl()));
    }

    public String getOriginalPosterForHomeChannel(long torrentId) {
        try {
            String poster = getDetails(torrentId).getPosterUrl().trim();
            return poster.isEmpty() ? null : poster;
        } catch (Exception exception) {
            return null;
        }
    }

    public String getOriginalPosterForHomeChannel(String detailUrl) {
        try {
            String posterUrl = getDetails(detailUrl).getPosterUrl();
            return posterUrl.trim().isEmpty() ? null : posterUrl;
        } catch (Exception exception) {
            return null;
        }
    }

    static String buildMainPath(int page, TorrentSort sort) {
        return "/browse/" + normalizePage(page) + "/0/0/" + routeValue(sort);
    }

    static String buildCategoryPath(int page, int categoryId, TorrentSort sort) {
        return "/browse/" + normalizePage(page) + "/" + categoryId + "/0/"
                + routeValue(sort);
    }

    static String buildSearchPath(int page, String query, TorrentSort sort)
            throws UnsupportedEncodingException {
        return buildSearchPath(page, query, sort, 0);
    }

    static String buildSearchPath(int page, String query, TorrentSort sort, int categoryId)
            throws UnsupportedEncodingException {
        String normalizedQuery = query == null ? "" : query.trim();
        String encodedQuery = URLEncoder.encode(normalizedQuery, "UTF-8");
        return "/search/" + normalizePage(page) + "/"
                + (categoryId > 0 ? categoryId : 0) + "/100/" + routeValue(sort)
                + "/" + encodedQuery;
    }

    public static List<TorrentItem> parseList(Document document, String baseUrl) {
        Objects.requireNonNull(document, "document");
        Document workingDocument = withBaseUri(document, baseUrl, null);
        List<TorrentItem> items = new ArrayList<TorrentItem>();
        for (Element row : workingDocument.select("tr.gai, tr.tum")) {
            TorrentItem item = parseTorrentRow(row, workingDocument, baseUrl);
            if (item != null) {
                items.add(item);
            }
        }
        return items;
    }

    /** One heading-delimited block of the /top page. */
    public static final class TopSection {
        @Nullable
        private final String slug;
        private final String title;
        private final List<TorrentItem> items;

        public TopSection(@Nullable String slug, String title, List<TorrentItem> items) {
            this.slug = slug;
            this.title = title == null ? "" : title;
            this.items = Collections.unmodifiableList(new ArrayList<>(items));
        }

        /** Category route without slashes, for example {@code kino}; null for the 24h block. */
        @Nullable
        public String getSlug() {
            return slug;
        }

        public String getTitle() {
            return title;
        }

        public List<TorrentItem> getItems() {
            return items;
        }
    }

    /**
     * Parses /top into its heading-delimited groups. Only the torrent tables are used;
     * the page's news block and headings without rows are ignored.
     */
    static List<TopSection> parseTopSections(Document document, String baseUrl) {
        Objects.requireNonNull(document, "document");
        Document workingDocument = withBaseUri(document, baseUrl, null);
        Element index = workingDocument.selectFirst("#index");
        List<TopSection> sections = new ArrayList<>();
        if (index == null) {
            return sections;
        }
        for (Element heading : index.select("> h2")) {
            Element table = nextTopTable(heading);
            if (table == null) {
                continue;
            }
            List<TorrentItem> items = new ArrayList<>();
            for (Element row : table.select("tr.gai, tr.tum")) {
                TorrentItem item = parseTorrentRow(row, workingDocument, baseUrl);
                if (item != null) {
                    items.add(item);
                    if (items.size() == TOP_SECTION_LIMIT) {
                        break;
                    }
                }
            }
            if (!items.isEmpty()) {
                sections.add(new TopSection(topSlug(heading),
                        heading.text().trim(), items));
            }
        }
        return sections;
    }

    @Nullable
    private static Element nextTopTable(Element heading) {
        Element sibling = heading.nextElementSibling();
        while (sibling != null && !"table".equals(sibling.tagName())
                && !"h2".equals(sibling.tagName())) {
            sibling = sibling.nextElementSibling();
        }
        return sibling != null && "table".equals(sibling.tagName()) ? sibling : null;
    }

    /** Extracts the category route from the heading link, e.g. /kino -> kino. */
    @Nullable
    private static String topSlug(Element heading) {
        Element link = heading.selectFirst("a[href]");
        if (link == null) {
            return null;
        }
        String href = link.attr("href").trim();
        int cut = href.indexOf('?');
        if (cut >= 0) {
            href = href.substring(0, cut);
        }
        cut = href.indexOf('#');
        if (cut >= 0) {
            href = href.substring(0, cut);
        }
        while (href.endsWith("/")) {
            href = href.substring(0, href.length() - 1);
        }
        int slash = href.lastIndexOf('/');
        String slug = slash >= 0 ? href.substring(slash + 1) : href;
        return slug.isEmpty() ? null : slug;
    }

    public static TorrentDetails parseDetails(Document document, String baseUrl,
                                              String detailUrl) {
        Objects.requireNonNull(document, "document");
        Document workingDocument = withBaseUri(document, baseUrl, detailUrl);
        TorrentDetails details = new TorrentDetails();

        Element heading = workingDocument.selectFirst("h1");
        details.setTitle(heading == null ? "" : heading.text());

        Element firstRow = workingDocument.selectFirst("table#details tr");
        Element contentCell = lastCell(firstRow);
        Element poster = firstImage(contentCell);
        if (poster == null) {
            poster = workingDocument.selectFirst("img[src]");
        }
        details.setPosterUrl(resolveUrl(poster, "src", workingDocument, baseUrl));

        if (contentCell != null) {
            Element description = contentCell.clone();
            description.select("script, style, textarea, .hidewrap, img").remove();
            String html = removeEmptyReleaseCreditLines(description.html()).trim();
            details.setDescription(html.isEmpty() ? "" : sanitizeDescriptionHtml(html));
        } else {
            details.setDescription("");
        }

        Element magnet = workingDocument.selectFirst("a[href^=magnet:]");
        details.setMagnetUrl(magnet == null ? "" : magnet.attr("href").trim());

        Element ratingRow = findRatingRow(workingDocument);
        details.setRating(compactRating(lastValueCell(ratingRow)));

        details.setSize(compactSize(detailsRowValue(workingDocument, "Размер")));
        details.setAdded(compactAdded(detailsRowValue(workingDocument, "Добавлен")));
        details.setSeeds(detailsRowValue(workingDocument, "Раздают"));
        details.setLeechers(detailsRowValue(workingDocument, "Качают"));

        List<TorrentItem> related = new ArrayList<TorrentItem>();
        for (Element fieldset : workingDocument.select("fieldset")) {
            Element legend = fieldset.selectFirst("legend");
            if (legend != null && "Связанные раздачи".equals(legend.text().trim())) {
                for (Element row : fieldset.select("tr.gai, tr.tum")) {
                    TorrentItem item = parseTorrentRow(row, workingDocument, baseUrl);
                    if (item != null) {
                        related.add(item);
                    }
                }
                break;
            }
        }
        details.setRelatedTorrents(related);
        details.setComments(parseComments(workingDocument));

        Element badge = firstBySelector(contentCell,
                "img[src*=kinopoisk.ru/rating/], a[href*=kinopoisk.ru] img[src*=rating]");
        if (badge == null) {
            badge = workingDocument.selectFirst(
                    "img[src*=kinopoisk.ru/rating/], a[href*=kinopoisk.ru] img[src*=rating]");
        }
        String badgeUrl = secureBadgeUrl(resolveUrl(badge, "src", workingDocument, baseUrl));
        details.setKinopoiskBadgeUrl(badgeUrl);

        Element kinopoiskLink = firstBySelector(contentCell, "a[href*=kinopoisk.ru]");
        if (kinopoiskLink == null) {
            kinopoiskLink = workingDocument.selectFirst("a[href*=kinopoisk.ru]");
        }
        String kinopoiskPosterUrl = kinopoiskLink == null
                ? "" : kinopoiskPosterUrl(kinopoiskLink.attr("href"));
        if (kinopoiskPosterUrl.isEmpty()) {
            kinopoiskPosterUrl = kinopoiskPosterUrl(badgeUrl);
        }
        details.setKinopoiskPosterUrl(kinopoiskPosterUrl);
        return details;
    }

    /**
     * Comment posts of the detail page: each comment is a `tr.c_h` header row
     * (author, date, optional "Оценил на" rating) followed by a row whose `td.c_t`
     * holds the body; rows are separated by filler cells.
     */
    static List<TorrentComment> parseComments(Document document) {
        List<TorrentComment> comments = new ArrayList<TorrentComment>();
        Set<String> seen = new LinkedHashSet<>();
        for (Element header : document.select("tr.c_h")) {
            Elements cells = header.select("td");
            if (cells.size() < 2) {
                continue;
            }
            String author = cells.get(0).text().trim();
            String date = compactAdded(cells.get(1).text());
            String rating = cells.size() > 2 ? cells.get(2).text().trim() : "";
            Element bodyRow = header.nextElementSibling();
            Element body = bodyRow == null ? null : bodyRow.selectFirst("td.c_t");
            String text = body == null ? "" : plainCommentText(body.html());
            if (author.isEmpty() || text.isEmpty()) {
                continue;
            }
            String key = author + '\n' + date + '\n' + rating + '\n' + text;
            if (seen.add(key)) {
                comments.add(new TorrentComment(author, date, rating, text));
            }
        }
        return comments;
    }

    /** Comment bodies are plain text: <br> becomes a newline, other markup is dropped. */
    static String plainCommentText(String html) {
        if (html == null || html.isEmpty()) {
            return "";
        }
        String withBreaks = html.replaceAll("(?i)<br\\s*/?>", "\u0001");
        String plain = Jsoup.parseBodyFragment(withBreaks).body().html()
                .replaceAll("<[^>]*>", "");
        plain = org.jsoup.parser.Parser.unescapeEntities(plain, false)
                .replace('\u0001', '\n');
        return plain.replace('\r', ' ')
                .replaceAll("[ \t]+", " ")
                .replaceAll("\n[ \t]+", "\n")
                .replaceAll("\n{3,}", "\n\n")
                .trim();
    }

    /**
     * Removes remote typography, text colors and backgrounds so the description follows the
     * app theme. Structure, links and text content are preserved.
     */
    public static String sanitizeDescriptionHtml(String html) {
        if (html == null || html.isEmpty()) {
            return "";
        }
        Element body = Jsoup.parseBodyFragment(html).body();
        for (Element element : body.getAllElements()) {
            element.removeAttr("face");
            List<String> colorAttributes = new ArrayList<String>();
            for (Attribute attribute : element.attributes().asList()) {
                String key = attribute.getKey().toLowerCase(Locale.US);
                if (key.contains("color") || key.equals("background")) {
                    colorAttributes.add(attribute.getKey());
                }
            }
            for (String key : colorAttributes) {
                element.removeAttr(key);
            }
            if (element.hasAttr("style")) {
                String sanitized = withoutRemoteStyling(element.attr("style"));
                if (sanitized.isEmpty()) {
                    element.removeAttr("style");
                } else {
                    element.attr("style", sanitized);
                }
            }
        }
        body.select("font, big, small").unwrap();
        body.select("a").unwrap();
        return body.html();
    }

    private static String withoutRemoteStyling(String style) {
        StringBuilder result = new StringBuilder();
        for (String declaration : style.split(";")) {
            int separator = declaration.indexOf(':');
            if (separator < 0) {
                continue;
            }
            String property = declaration.substring(0, separator).trim().toLowerCase(Locale.US);
            if (property.startsWith("font") || property.contains("color")
                    || property.startsWith("background")) {
                continue;
            }
            if (result.length() > 0) {
                result.append(';');
            }
            result.append(declaration.trim());
        }
        return result.toString();
    }

    /** Sorts a merged list exactly as the selected site sort expects. */
    public static void sortItems(List<TorrentItem> items, TorrentSort sort) {
        if (items == null || sort == null) {
            return;
        }
        // Comparator.comparingLong/reversed need API 24, minSdk is 23: compare longs directly.
        Comparator<TorrentItem> comparator;
        switch (sort) {
            case NEWEST_DESC:
                comparator = (a, b) -> compareLong(b.getTorrentId(), a.getTorrentId());
                break;
            case NEWEST_ASC:
                comparator = (a, b) -> compareLong(a.getTorrentId(), b.getTorrentId());
                break;
            case SEEDERS:
                comparator = (a, b) -> compareLong(counter(b.getSeeds()), counter(a.getSeeds()));
                break;
            case LEECHERS:
                comparator = (a, b) -> compareLong(counter(b.getLeechers()), counter(a.getLeechers()));
                break;
            case SIZE_DESC:
                comparator = (a, b) -> compareLong(sizeBytes(b.getSize()), sizeBytes(a.getSize()));
                break;
            case SIZE_ASC:
                comparator = (a, b) -> compareLong(sizeBytes(a.getSize()), sizeBytes(b.getSize()));
                break;
            default:
                comparator = null;
                break;
        }
        if (comparator != null) {
            Collections.sort(items, comparator);
        }
    }

    private static int compareLong(long a, long b) {
        return a < b ? -1 : (a > b ? 1 : 0);
    }

    private static long counter(String value) {
        java.util.regex.Matcher matcher =
                java.util.regex.Pattern.compile("(?i)([\\d.,]+)\\s*([k])?")
                        .matcher(value == null ? "" : value);
        if (!matcher.find()) {
            return 0;
        }
        double number;
        try {
            number = Double.parseDouble(matcher.group(1).replace(',', '.'));
        } catch (NumberFormatException exception) {
            return 0;
        }
        return Math.round("k".equalsIgnoreCase(matcher.group(2)) ? number * 1000 : number);
    }

    private static long sizeBytes(String value) {
        java.util.regex.Matcher matcher =
                java.util.regex.Pattern.compile("(?i)([\\d.,]+)\\s*(TB|GB|MB|KB|B)?")
                        .matcher(value == null ? "" : value);
        if (!matcher.find()) {
            return 0;
        }
        double number;
        try {
            number = Double.parseDouble(matcher.group(1).replace(',', '.'));
        } catch (NumberFormatException exception) {
            return 0;
        }
        String unit = matcher.group(2) == null ? "B" : matcher.group(2).toUpperCase(Locale.US);
        long multiplier;
        switch (unit) {
            case "TB": multiplier = 1024L * 1024 * 1024 * 1024; break;
            case "GB": multiplier = 1024L * 1024 * 1024; break;
            case "MB": multiplier = 1024L * 1024; break;
            case "KB": multiplier = 1024L; break;
            default: multiplier = 1; break;
        }
        return Math.round(number * multiplier);
    }

    public static boolean isRutorCatalogDocument(Document document) {
        return document != null && document.selectFirst(
                "tr.gai a[href*=/torrent/], tr.tum a[href*=/torrent/]") != null;
    }

    public static boolean isValidDetailUrl(String detailUrl) {
        if (detailUrl == null || detailUrl.trim().isEmpty()) {
            return false;
        }
        try {
            String normalized = normalizeHttpUrl(detailUrl, FALLBACK_BASE_URL);
            if (normalized.isEmpty()) {
                return false;
            }
            URL url = new URL(normalized);
            String path = url.getPath();
            return path != null && path.startsWith("/torrent/")
                    && DETAIL_ID_PATTERN.matcher(path).find();
        } catch (Exception exception) {
            return false;
        }
    }

    public static String rewriteToDirectBase(String detailUrl, String baseUrl)
            throws IOException {
        String normalized = normalizeHttpUrl(detailUrl, baseUrl);
        if (normalized.isEmpty()) {
            throw new RutorException(RutorException.Kind.INVALID_LINK, "");
        }
        try {
            URL url = new URL(normalized);
            String path = url.getPath();
            if (path == null || !path.startsWith("/torrent/")
                    || !DETAIL_ID_PATTERN.matcher(path).find()) {
                throw new RutorException(RutorException.Kind.INVALID_LINK, "");
            }
            return trimTrailingSlash(baseUrl) + url.getFile();
        } catch (IOException exception) {
            throw exception;
        } catch (Exception exception) {
            throw new RutorException(RutorException.Kind.INVALID_LINK, "", exception);
        }
    }

    static String normalizeHttpUrl(String value, String baseUrl) {
        if (value == null) {
            return "";
        }
        String normalized = value.trim();
        if (normalized.isEmpty()) {
            return "";
        }
        String lower = normalized.toLowerCase(java.util.Locale.US);
        if (lower.startsWith("http://") || lower.startsWith("https://")) {
            return normalized;
        }
        if (normalized.startsWith("//")) {
            String base = baseUrl == null ? "" : baseUrl.trim();
            String scheme = base.regionMatches(true, 0, "http://", 0, 7)
                    ? "http:" : "https:";
            return scheme + normalized;
        }
        if (normalized.startsWith("/")) {
            return trimTrailingSlash(baseUrl) + normalized;
        }
        return "";
    }

    static String kinopoiskPosterUrl(String link) {
        if (link == null) {
            return "";
        }
        Matcher matcher = KINOPOISK_POSTER_PATTERN.matcher(link);
        return matcher.find() ? KINOPOISK_POSTER_PREFIX + matcher.group(1) + ".jpg" : "";
    }

    /** Percent-encodes a URL so it is safe to pass as an HTTP header value. */
    public static String asciiHeaderValue(String url) {
        if (url == null) {
            return null;
        }
        String trimmed = url.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        StringBuilder encoded = new StringBuilder(trimmed.length());
        for (byte raw : trimmed.getBytes(StandardCharsets.UTF_8)) {
            int value = raw & 0xff;
            if (value >= 0x21 && value <= 0x7e) {
                encoded.append((char) value);
            } else {
                encoded.append(String.format(Locale.US, "%%%02X", value));
            }
        }
        return encoded.toString();
    }

    private static Document connect(SelectedSource source, String url, int timeoutMs)
            throws IOException {
        try (Response response = source.newCall(NetworkClient.getInstance().appContext(),
                mirrorRequest(url, source.baseUrl), timeoutMs).execute()) {
            return parseDocument(response);
        }
    }

    private static Request mirrorRequest(String url, String referrer) {
        Request.Builder request = new Request.Builder()
                .url(url)
                .header("User-Agent", Constants.USER_AGENT)
                .get();
        String referer = asciiHeaderValue(referrer);
        if (referer != null) {
            request.header("Referer", referer);
        }
        return request.build();
    }

    private static Document parseDocument(Response response) throws IOException {
        if (!response.isSuccessful()) {
            throw new IOException("HTTP " + response.code());
        }
        ResponseBody body = response.body();
        if (body == null) {
            throw new RutorException(RutorException.Kind.EMPTY_RESPONSE, "");
        }
        MediaType contentType = body.contentType();
        java.nio.charset.Charset responseCharset = contentType == null
                ? null : contentType.charset();
        String charset = responseCharset == null ? null : responseCharset.name();
        InputStream input = body.byteStream();
        return Jsoup.parse(input, charset, response.request().url().toString());
    }

    private List<TorrentItem> loadList(String path, RutorException.Kind errorKind)
            throws IOException {
        IOException lastError = null;
        Set<SelectedSource> attempted = new HashSet<>();
        SelectedSource source;
        while ((source = resolveSource(attempted)) != null) {
            String baseUrl = source.baseUrl;
            try {
                Document document = connect(source, baseUrl + path,
                        Constants.DIRECT_TIMEOUT_MS);
                return parseList(document, baseUrl);
            } catch (Exception exception) {
                lastError = asIOException(exception);
                attempted.add(source);
                SELECTED_SOURCE.compareAndSet(source, null);
            }
        }
        throw unavailable(lastError, errorKind);
    }

    private List<TopSection> loadTopSections() throws IOException {
        IOException lastError = null;
        Set<SelectedSource> attempted = new HashSet<>();
        SelectedSource source;
        while ((source = resolveSource(attempted)) != null) {
            String baseUrl = source.baseUrl;
            try {
                Document document = connect(source, baseUrl + "/top",
                        Constants.DIRECT_TIMEOUT_MS);
                List<TopSection> sections = parseTopSections(document, baseUrl);
                if (sections.isEmpty()) {
                    // A challenge or a changed page must not silently look like an empty list.
                    throw new IOException("Top page has no torrent sections");
                }
                return sections;
            } catch (Exception exception) {
                lastError = asIOException(exception);
                attempted.add(source);
                SELECTED_SOURCE.compareAndSet(source, null);
            }
        }
        throw unavailable(lastError, RutorException.Kind.LOAD_LIST);
    }

    /** Drops the previous configuration's selection without waiting for its probes. */
    public static void resetSourceSelection() {
        SELECTED_SOURCE.set(null);
    }

    private static SelectedSource resolveSource(Set<SelectedSource> attempted) {
        NetworkClient client = NetworkClient.getInstance();
        synchronized (DIRECT_SOURCE_LOCK) {
            while (!Thread.currentThread().isInterrupted()) {
                NetworkClient.MirrorNetwork network = client.mirrorNetwork();
                SelectedSource cached = SELECTED_SOURCE.get();
                if (cached != null && cached.client == network.client && !attempted.contains(cached)) {
                    return cached;
                }
                SelectedSource selected = probeSource(client, network, attempted);
                // Check and publish under the same monitor that replaces the client.
                synchronized (client) {
                    if (network.client != client.getCurrentClient()) {
                        continue;
                    }
                    if (selected != null && !Thread.currentThread().isInterrupted()) {
                        SELECTED_SOURCE.set(selected);
                        Log.i(TAG, "Selected public Rutor source: "
                                + (selected.route == null ? selected.baseUrl : selected.route));
                        return selected;
                    }
                    return null;
                }
            }
            return null;
        }
    }

    private static SelectedSource probeSource(NetworkClient client,
                                               NetworkClient.MirrorNetwork network,
                                               Set<SelectedSource> attempted) {
        if (network.config.proxyType == NetworkSettings.ProxyType.OFF) {
            Set<MirrorProber.Choice> excluded = new HashSet<>();
            for (SelectedSource failed : attempted) {
                if (failed.client == network.client && failed.route != null) {
                    excluded.add(failed.route);
                }
            }
            MirrorProber.Choice choice = new MirrorProber(network, client.appContext(), null)
                    .probe(excluded);
            return choice == null ? null : new SelectedSource(network.client, choice.baseUrl, choice);
        }
        List<String> bases = NetworkSettings.directBases(client.appContext());
        List<String> candidates = new ArrayList<>();
        for (String baseUrl : orderedDirectBases(network.config, bases)) {
            if (!attempted.contains(new SelectedSource(network.client, baseUrl, null))) {
                candidates.add(baseUrl);
            }
        }
        String selected = probeCandidates(candidates, network.client);
        return selected == null ? null : new SelectedSource(network.client, selected, null);
    }

    /** Probes the configured proxy by mirror name, keeping the existing mirror priority. */
    private static String probeCandidates(List<String> targets, OkHttpClient client) {
        int size = targets.size();
        if (size == 0) {
            return null;
        }
        ExecutorCompletionService<ProbeResult> completion =
                new ExecutorCompletionService<ProbeResult>(PROBE_EXECUTOR);
        List<MirrorProbe> probes = new ArrayList<MirrorProbe>(size);
        Boolean[] results = new Boolean[size];
        for (int index = 0; index < size; index++) {
            MirrorProbe probe = new MirrorProbe(targets.get(index), index, client);
            probes.add(probe);
            completion.submit(probe);
        }
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(
                Constants.PROBE_TIMEOUT_MS + 2000L);
        int remaining = size;
        int selected = -1;
        try {
            while (remaining > 0) {
                long waitNanos = deadline - System.nanoTime();
                if (waitNanos <= 0) {
                    break;
                }
                Future<ProbeResult> future = completion.poll(waitNanos, TimeUnit.NANOSECONDS);
                if (future == null) {
                    break;
                }
                ProbeResult result = future.get();
                remaining--;
                results[result.index] = result.available;
                selected = firstConfirmedSuccess(results);
                if (selected >= 0) {
                    break;
                }
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException exception) {
            Log.e(TAG, "Mirror probe failed", exception);
        } finally {
            for (MirrorProbe probe : probes) {
                probe.cancel();
            }
        }
        int chosen = selected >= 0 ? selected : firstAnySuccess(results);
        return chosen >= 0 ? targets.get(chosen) : null;
    }

    static int firstConfirmedSuccess(Boolean[] results) {
        for (int index = 0; index < results.length; index++) {
            if (Boolean.TRUE.equals(results[index])) {
                return index;
            }
            if (results[index] == null) {
                return -1;
            }
        }
        return -1;
    }

    static int firstAnySuccess(Boolean[] results) {
        for (int index = 0; index < results.length; index++) {
            if (Boolean.TRUE.equals(results[index])) {
                return index;
            }
        }
        return -1;
    }

    /** A mirror and the client configuration under which it was selected. */
    static final class SelectedSource {
        private final OkHttpClient client;
        private final String baseUrl;
        private final MirrorProber.Choice route;

        SelectedSource(OkHttpClient client, String baseUrl, MirrorProber.Choice route) {
            this.client = client;
            this.baseUrl = baseUrl;
            this.route = route;
        }

        Call newCall(android.content.Context context, Request request, int timeoutMs) {
            if (route == null) {
                return NetworkClient.newCall(client, request, timeoutMs, null, null);
            }
            return NetworkClient.newMirrorCall(client, context, request, timeoutMs, route.address,
                    MirrorProber.KVN_TLS.equals(route.stage));
        }

        @Override
        public boolean equals(Object other) {
            if (!(other instanceof SelectedSource)) {
                return false;
            }
            SelectedSource source = (SelectedSource) other;
            return client == source.client && baseUrl.equals(source.baseUrl)
                    && Objects.equals(route, source.route);
        }

        @Override
        public int hashCode() {
            return Objects.hash(client, baseUrl, route);
        }
    }

    private static final class ProbeResult {
        final int index;
        final boolean available;

        ProbeResult(int index, boolean available) {
            this.index = index;
            this.available = available;
        }
    }

    private static final class MirrorProbe implements Callable<ProbeResult> {
        private final String baseUrl;
        private final int index;
        private final OkHttpClient client;
        private volatile Call call;
        private volatile boolean cancelled;

        MirrorProbe(String baseUrl, int index, OkHttpClient client) {
            this.baseUrl = baseUrl;
            this.index = index;
            this.client = client;
        }

        @Override
        public ProbeResult call() {
            if (cancelled) {
                return new ProbeResult(index, false);
            }
            String probeUrl = browseProbeUrl(baseUrl);
            Call current = NetworkClient.newCall(client, mirrorRequest(probeUrl, baseUrl),
                    Constants.PROBE_TIMEOUT_MS, null, null);
            call = current;
            if (cancelled) {
                current.cancel();
                return new ProbeResult(index, false);
            }
            try (Response response = current.execute()) {
                Document document = parseDocument(response);
                boolean available = isRutorCatalogDocument(document);
                if (!available) {
                    Log.w(TAG, "Probe returned no Rutor rows: " + probeUrl
                            + ", title=" + (document.title().isEmpty()
                            ? "<empty>" : document.title()));
                }
                return new ProbeResult(index, available);
            } catch (Exception exception) {
                Log.e(TAG, "Probe failed: " + probeUrl, exception);
                return new ProbeResult(index, false);
            }
        }

        void cancel() {
            cancelled = true;
            Call current = call;
            if (current != null) {
                current.cancel();
            }
        }
    }

    private static String browseProbeUrl(String baseUrl) {
        String base = baseUrl.endsWith("/")
                ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        return base + "/browse/0/1/0/2";
    }

    static List<String> orderedDirectBases(NetworkSettings.Config config, List<String> bases) {
        String preferredBase = config == null ? "auto" : config.preferredMirror;
        if (preferredBase == null || "auto".equalsIgnoreCase(preferredBase)
                || !bases.contains(preferredBase)) {
            return bases;
        }
        List<String> ordered = new ArrayList<String>();
        ordered.add(preferredBase);
        for (String baseUrl : bases) {
            if (!preferredBase.equals(baseUrl)) {
                ordered.add(baseUrl);
            }
        }
        return ordered;
    }

    /** Non-blocking snapshot for UI and storage code; falls back until a probe completes. */
    public static String getSelectedBaseUrl() {
        SelectedSource selected = SELECTED_SOURCE.get();
        return selected != null ? selected.baseUrl : FALLBACK_BASE_URL;
    }

    private static TorrentItem parseTorrentRow(Element row, Document document,
                                               String baseUrl) {
        List<Element> cells = row.select("td");
        if (cells.size() < 4) {
            return null;
        }
        Element titleCell = cells.get(1);
        Element anchor = titleCell.selectFirst("a[href^=/torrent/]");
        if (anchor == null) {
            anchor = titleCell.selectFirst("a[href*=/torrent/]");
        }
        if (anchor == null) {
            return null;
        }

        String detailUrl = resolveUrl(anchor, "href", document, baseUrl);
        if (detailUrl.isEmpty()) {
            return null;
        }
        try {
            detailUrl = rewriteToDirectBase(detailUrl, baseUrl);
        } catch (Exception exception) {
            return null;
        }

        Element statisticsCell = cells.get(cells.size() - 1);
        String seeds = textOrZero(firstBySelector(statisticsCell, "span.green"));
        String leechers = textOrZero(firstBySelector(statisticsCell, "span.red"));
        long torrentId = TorrentJsonCodec.extractTorrentId(detailUrl);
        return new TorrentItem(anchor.text(), cells.get(cells.size() - 2).text(),
                seeds, leechers, torrentId, "");
    }

    private static Document withBaseUri(Document document, String baseUrl,
                                        String detailUrl) {
        Document workingDocument = document.clone();
        String effectiveBase = baseUrl == null || baseUrl.trim().isEmpty()
                ? detailUrl : baseUrl;
        workingDocument.setBaseUri(effectiveBase == null ? "" : effectiveBase);
        return workingDocument;
    }

    private static String resolveUrl(Element element, String attribute, Document document,
                                     String baseUrl) {
        if (element == null) {
            return "";
        }
        String absolute = normalizeHttpUrl(element.absUrl(attribute), baseUrl);
        if (!absolute.isEmpty()) {
            return absolute;
        }
        return normalizeHttpUrl(element.attr(attribute), baseUrl);
    }

    private static Element lastCell(Element row) {
        if (row == null) {
            return null;
        }
        List<Element> cells = row.select("td");
        return cells.isEmpty() ? null : cells.get(cells.size() - 1);
    }

    private static String lastValueCell(Element row) {
        if (row == null) {
            return "";
        }
        List<Element> cells = row.select("td");
        return cells.size() < 2 ? "" : cells.get(1).text();
    }

    private static Element firstImage(Element element) {
        return element == null ? null : element.selectFirst("img[src]");
    }

    private static Element firstBySelector(Element element, String selector) {
        return element == null ? null : element.selectFirst(selector);
    }

    private static Element findRatingRow(Document document) {
        for (Element row : document.select("table#details tr")) {
            Element header = row.selectFirst("td.header");
            if (header != null && "Оценка".equals(header.text().trim())) {
                return row;
            }
        }
        return null;
    }

    /** Value of a `td.header`-labeled details row; "" when the row or value is absent. */
    private static String detailsRowValue(Document document, String headerPrefix) {
        for (Element row : document.select("table#details tr")) {
            Element header = row.selectFirst("td.header");
            if (header != null && header.text().trim().startsWith(headerPrefix)) {
                return lastValueCell(row).trim();
            }
        }
        return "";
    }

    /** Drops the machine-readable "(2340258972 Bytes)" suffix from the size cell. */
    private static String compactSize(String raw) {
        Matcher matcher = READABLE_SIZE_PATTERN.matcher(raw);
        return matcher.matches() ? matcher.group(1).trim() : raw;
    }

    /** Keeps only the dd.MM.yyyy HH:mm part of the "Добавлен" value. */
    private static String compactAdded(String raw) {
        String value = raw == null ? "" : raw.trim();
        Matcher matcher = ADDED_DATE_PATTERN.matcher(value);
        if (matcher.find()) {
            String hour = matcher.group(4);
            if (hour.length() == 1) {
                hour = "0" + hour;
            }
            return matcher.group(1) + "." + matcher.group(2) + "." + matcher.group(3)
                    + " " + hour + ":" + matcher.group(5);
        }
        int relative = value.indexOf(" (");
        return relative > 0 ? value.substring(0, relative).trim() : value;
    }

    private static String compactRating(String raw) {
        Matcher matcher = RATING_PATTERN.matcher(raw);
        return matcher.find() ? matcher.group(1) + ", " + matcher.group(2) : raw.trim();
    }

    private static String removeEmptyReleaseCreditLines(String html) {
        Matcher matcher = RELEASE_LINE_PATTERN.matcher(html);
        StringBuffer result = new StringBuffer();
        while (matcher.find()) {
            String line = matcher.group(2);
            String text = Jsoup.parseBodyFragment(line).text()
                    .replace('\u00a0', ' ').trim();
            String replacement = EMPTY_RELEASE_CREDIT_PATTERN.matcher(text).matches()
                    ? matcher.group(1) : matcher.group();
            matcher.appendReplacement(result, Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(result);
        return result.toString();
    }

    private static String secureBadgeUrl(String url) {
        return url.regionMatches(true, 0, "http://", 0, "http://".length())
                ? "https://" + url.substring("http://".length()) : url;
    }

    private static String textOrZero(Element element) {
        String text = element == null ? "" : element.text().trim();
        return text.isEmpty() ? "0" : text;
    }

    private static int normalizePage(int page) {
        return Math.max(page, 0);
    }

    private static int routeValue(TorrentSort sort) {
        TorrentSort effective = sort == null ? TorrentSort.SEEDERS : sort;
        return effective.getRouteValue();
    }

    private static String trimTrailingSlash(String value) {
        if (value == null) {
            return "";
        }
        String trimmed = value.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }

    private static IOException asIOException(Exception exception) {
        return exception instanceof IOException
                ? (IOException) exception : new IOException(exception.getMessage(), exception);
    }

    private static IOException unavailable(IOException lastError,
                                           RutorException.Kind kind) {
        String detail = "";
        if (lastError != null) {
            String message = lastError.getMessage();
            if (message != null && !message.trim().isEmpty()) {
                detail = message.trim();
            }
        }
        return new RutorException(kind, detail, lastError);
    }
}
