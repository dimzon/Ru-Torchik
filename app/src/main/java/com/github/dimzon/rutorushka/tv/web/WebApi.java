package com.github.dimzon.rutorushka.tv.web;

import android.content.Context;
import android.net.Uri;
import android.text.TextUtils;
import android.util.Log;

import com.github.dimzon.rutorushka.tv.R;
import com.github.dimzon.rutorushka.tv.data.FavoriteEnricher;
import com.github.dimzon.rutorushka.tv.data.FavoritesStore;
import com.github.dimzon.rutorushka.tv.data.HomeTorrentItemsStore;
import com.github.dimzon.rutorushka.tv.data.NetworkClient;
import com.github.dimzon.rutorushka.tv.data.RutorParser;
import com.github.dimzon.rutorushka.tv.data.SearchHistoryStore;
import com.github.dimzon.rutorushka.tv.data.TorrentComment;
import com.github.dimzon.rutorushka.tv.data.TorrentDetails;
import com.github.dimzon.rutorushka.tv.data.TorrentItem;
import com.github.dimzon.rutorushka.tv.data.TorrentJsonCodec;
import com.github.dimzon.rutorushka.tv.data.TorrentSort;
import com.github.dimzon.rutorushka.tv.data.TorrentStoreRepository;
import com.github.dimzon.rutorushka.tv.data.WatchHistoryStore;
import com.github.dimzon.rutorushka.tv.ui.RutorSection;
import com.github.dimzon.rutorushka.tv.ui.SectionState;
import com.github.dimzon.rutorushka.tv.ui.TopFeed;
import com.github.dimzon.rutorushka.tv.utils.Constants;
import com.github.dimzon.rutorushka.tv.web.dto.WebActionResponse;
import com.github.dimzon.rutorushka.tv.web.dto.WebCategory;
import com.github.dimzon.rutorushka.tv.web.dto.WebComment;
import com.github.dimzon.rutorushka.tv.web.dto.WebConfig;
import com.github.dimzon.rutorushka.tv.web.dto.WebError;
import com.github.dimzon.rutorushka.tv.web.dto.WebItemRequest;
import com.github.dimzon.rutorushka.tv.web.dto.WebListResponse;
import com.github.dimzon.rutorushka.tv.web.dto.WebSection;
import com.github.dimzon.rutorushka.tv.web.dto.WebSortOption;
import com.github.dimzon.rutorushka.tv.web.dto.WebTorrentDetails;
import com.github.dimzon.rutorushka.tv.web.dto.WebTorrentItem;
import com.google.gson.Gson;

import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import fi.iki.elonen.NanoHTTPD;
import fi.iki.elonen.NanoHTTPD.IHTTPSession;
import fi.iki.elonen.NanoHTTPD.Method;
import fi.iki.elonen.NanoHTTPD.Response;
import fi.iki.elonen.NanoHTTPD.Response.Status;
import okhttp3.Request;

/** JSON API and static assets for the phone remote. */
final class WebApi {
    private static final String TAG = "RutorushkaWebApi";
    private static final int PAGE_SIZE = 25;
    private static final int IMAGE_TIMEOUT_MS = 15000;
    private static final ExecutorService SEARCH_EXECUTOR = Executors.newFixedThreadPool(4,
            runnable -> {
                Thread thread = new Thread(runnable, "rutor-web-search");
                thread.setDaemon(true);
                return thread;
            });

    private final Context context;
    private final Gson gson = new Gson();
    private final HomeTorrentItemsStore favoritesStore;
    private final HomeTorrentItemsStore historyStore;
    private final FavoritesStore favorites;
    private final FavoriteEnricher favoriteEnricher;
    private final WatchHistoryStore watchHistory;
    private final SearchHistoryStore searchHistory;
    private final WebRemoteLauncher launcher;

    WebApi(Context context) {
        this.context = context;
        this.favoritesStore = new HomeTorrentItemsStore(context, TorrentStoreRepository.FAVORITES);
        this.historyStore = new HomeTorrentItemsStore(context, TorrentStoreRepository.WATCH_HISTORY);
        this.favorites = new FavoritesStore(context);
        this.favoriteEnricher = new FavoriteEnricher(context);
        this.watchHistory = new WatchHistoryStore(context);
        this.searchHistory = new SearchHistoryStore(context);
        this.launcher = new WebRemoteLauncher(context);
    }

    Response handle(String path, IHTTPSession session) {
        try {
            if (Method.GET == session.getMethod()) {
                return get(path, session.getParms());
            }
            if (Method.POST == session.getMethod()) {
                Map<String, String> files = new HashMap<>();
                session.parseBody(files);
                return post(path, session.getParms(), files);
            }
            return error(Status.BAD_REQUEST, context.getString(R.string.error_load_list));
        } catch (Exception exception) {
            Log.e(TAG, "Web remote request failed: " + path, exception);
            return error(Status.INTERNAL_ERROR, context.getString(R.string.network_error));
        }
    }

    private Response get(String path, Map<String, String> params) {
        if (path.isEmpty() || "index.html".equals(path)) {
            return asset("web/index.html", "text/html; charset=utf-8");
        }
        if ("styles.css".equals(path)) {
            return asset("web/styles.css", "text/css; charset=utf-8");
        }
        if ("app.js".equals(path)) {
            return asset("web/app.js", "application/javascript; charset=utf-8");
        }
        if ("notices".equals(path)) {
            return asset("THIRD_PARTY_NOTICES.txt", "text/plain; charset=utf-8");
        }
        if ("api/config".equals(path)) {
            return json(config());
        }
        if ("api/list".equals(path)) {
            return list(params);
        }
        if ("api/details".equals(path)) {
            return details(params);
        }
        if ("api/search-history".equals(path)) {
            return json(searchHistory.items());
        }
        if ("api/image".equals(path)) {
            return image(params);
        }
        return error(Status.NOT_FOUND, context.getString(R.string.error_load_list));
    }

    private Response post(String path, Map<String, String> params,
                          Map<String, String> files) {
        String rawItem = params.get("item");
        if (TextUtils.isEmpty(rawItem)) {
            rawItem = files.get("postData");
        }
        String rawId = params.get("id");
        if ("api/favorite".equals(path)) {
            TorrentItem item = parseItem(rawItem, rawId);
            if (item == null) {
                return error(Status.BAD_REQUEST, context.getString(R.string.error_invalid_link));
            }
            boolean favorite = favorites.toggle(item);
            WebActionResponse response = new WebActionResponse(true);
            response.favorite = favorite;
            return json(response);
        }
        if ("api/history/remove".equals(path)) {
            long id = parseInt(param(params, "id", "0"));
            if (id <= 0 || !watchHistory.remove(id)) {
                return error(Status.BAD_REQUEST, context.getString(R.string.error_invalid_link));
            }
            return json(new WebActionResponse(true));
        }
        if ("api/play".equals(path)) {
            TorrentItem item = parseItem(rawItem, rawId);
            if (item == null || item.getTorrentId() <= 0) {
                return error(Status.BAD_REQUEST, context.getString(R.string.error_invalid_link));
            }
            launcher.launch(item);
            return json(new WebActionResponse(true));
        }
        return error(Status.NOT_FOUND, context.getString(R.string.error_load_list));
    }

    private WebConfig config() {
        List<WebSection> sections = new ArrayList<>();
        List<WebCategory> categories = new ArrayList<>();
        for (RutorSection section : new SectionState(context).visibleSections()) {
            if (section == RutorSection.SETTINGS) {
                continue;
            }
            String kind;
            int categoryId = 0;
            if (section.isSearch()) {
                kind = "search";
            } else if (section.isFavorites()) {
                kind = "favorites";
            } else if (section.isHistory()) {
                kind = "history";
            } else if (section.isTop()) {
                kind = "top";
            } else {
                kind = "category";
                Integer id = section.getCategoryId();
                categoryId = id == null ? 0 : id;
                categories.add(new WebCategory(categoryId,
                        context.getString(section.getLabelRes())));
            }
            sections.add(new WebSection(section.name(), kind, categoryId,
                    context.getString(section.getLabelRes())));
        }
        List<WebSortOption> sorts = new ArrayList<>();
        for (TorrentSort sort : TorrentSort.values()) {
            sorts.add(new WebSortOption(sort.getRouteValue(), sortLabel(sort)));
        }

        Map<String, String> labels = new LinkedHashMap<>();
        labels.put("catalog", context.getString(R.string.web_remote_catalog));
        labels.put("search", context.getString(R.string.category_search));
        labels.put("favorites", context.getString(R.string.category_favorites));
        labels.put("history", context.getString(R.string.category_watch_history));
        labels.put("searchHistory", context.getString(R.string.keyboard_history_title));
        labels.put("searchHint", context.getString(R.string.search_hint));
        labels.put("searchAction", context.getString(R.string.search_action));
        labels.put("sortTitle", context.getString(R.string.sort_title));
        labels.put("loadMore", context.getString(R.string.web_remote_load_more));
        labels.put("details", context.getString(R.string.web_remote_details));
        labels.put("watch", context.getString(R.string.watch));
        labels.put("addFavorite", context.getString(R.string.add_favorite));
        labels.put("removeFavorite", context.getString(R.string.remove_favorite));
        labels.put("noTorrents", context.getString(R.string.no_torrents));
        labels.put("loading", context.getString(R.string.content_loading));
        labels.put("error", context.getString(R.string.error_load_list));
        labels.put("comments", context.getString(R.string.comments));
        labels.put("commentsMissing", context.getString(R.string.comments_missing));
        labels.put("related", context.getString(R.string.related_torrents));
        labels.put("description", context.getString(R.string.details_show_description));
        labels.put("back", context.getString(R.string.web_remote_back));
        labels.put("size", context.getString(R.string.web_remote_size));
        labels.put("added", context.getString(R.string.web_remote_added));
        labels.put("noMagnet", context.getString(R.string.web_remote_no_magnet));
        labels.put("favoriteAdded", context.getString(R.string.favorite_added));
        labels.put("favoriteRemoved", context.getString(R.string.favorite_removed));
        labels.put("playStarted", context.getString(R.string.web_remote_play_started));
        labels.put("sections", context.getString(R.string.web_remote_sections));
        labels.put("favoritesEmpty", context.getString(R.string.favorites_empty));
        labels.put("historyEmpty", context.getString(R.string.watch_history_empty));
        labels.put("searchEmpty", context.getString(R.string.search_empty_results));
        labels.put("noNetwork", context.getString(R.string.network_error));
        return new WebConfig(sections, categories, sorts, labels);
    }

    private List<Integer> enabledCategoryIds() {
        List<Integer> ids = new ArrayList<>();
        for (RutorSection section : new SectionState(context).visibleSections()) {
            Integer id = section.getCategoryId();
            if (id != null && id > 0) {
                ids.add(id);
            }
        }
        return ids;
    }

    private List<Integer> requestedCategories(Map<String, String> params, int category) {
        List<Integer> enabled = enabledCategoryIds();
        String raw = param(params, "categories", "");
        if (!TextUtils.isEmpty(raw)) {
            Set<Integer> wanted = new HashSet<>();
            for (String piece : raw.split(",")) {
                int id = parseInt(piece.trim());
                if (id > 0) {
                    wanted.add(id);
                }
            }
            List<Integer> selected = new ArrayList<>();
            for (int id : enabled) {
                if (wanted.contains(id)) {
                    selected.add(id);
                }
            }
            if (!selected.isEmpty()) {
                return selected;
            }
        }
        if (category > 0 && enabled.contains(category)) {
            return Collections.singletonList(category);
        }
        return enabled;
    }

    private SearchResult searchCategories(String query, int page, TorrentSort sort,
                                          List<Integer> categoryIds) throws IOException {
        List<Callable<List<TorrentItem>>> tasks = new ArrayList<>();
        for (final int id : categoryIds) {
            tasks.add(() -> {
                try {
                    return new RutorParser().searchTorrents(query, page, sort, id);
                } catch (Exception exception) {
                    Log.w(TAG, "Search in category " + id + " failed", exception);
                    return Collections.emptyList();
                }
            });
        }
        SearchResult result = new SearchResult();
        Set<Long> seen = new HashSet<>();
        int failures = 0;
        try {
            for (Future<List<TorrentItem>> future : SEARCH_EXECUTOR.invokeAll(tasks)) {
                List<TorrentItem> part = future.get();
                if (part.isEmpty()) {
                    failures++;
                }
                for (TorrentItem item : part) {
                    if (item.getTorrentId() > 0
                            && seen.add(item.getTorrentId())) {
                        result.items.add(item);
                    }
                }
                if (part.size() >= PAGE_SIZE) {
                    result.hasMore = true;
                }
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IOException(exception);
        } catch (ExecutionException exception) {
            throw new IOException(exception.getCause());
        }
        if (!tasks.isEmpty() && failures == tasks.size()) {
            throw new IOException("All category searches failed");
        }
        RutorParser.sortItems(result.items, sort);
        return result;
    }

    private static final class SearchResult {
        private final List<TorrentItem> items = new ArrayList<>();
        private boolean hasMore;
    }

    private Response list(Map<String, String> params) {
        String kind = param(params, "kind", "category");
        int page = Math.max(0, parseInt(param(params, "page", "0")));
        int category = parseInt(param(params, "category", "0"));
        TorrentSort sort = TorrentSort.fromRouteValue(parseInt(param(params, "sort", "0")));
        List<TorrentItem> items;
        boolean hasMore = false;
        boolean searchCompleted = false;
        try {
            RutorParser parser = new RutorParser();
            if ("category".equals(kind)) {
                if (category <= 0) {
                    List<Integer> enabled = enabledCategoryIds();
                    category = enabled.isEmpty() ? 0 : enabled.get(0);
                }
                items = category > 0 ? parser.getCategoryList(page, category, sort)
                        : new ArrayList<TorrentItem>();
            } else if ("top".equals(kind)) {
                items = page > 0 ? new ArrayList<TorrentItem>()
                        : TopFeed.flatten(parser.getTopSections(),
                                new SectionState(context).visibleSections());
            } else if ("search".equals(kind)) {
                String query = param(params, "q", "").trim();
                if (query.isEmpty()) {
                    return json(new WebListResponse(new ArrayList<WebTorrentItem>(), false));
                }
                if (page == 0) {
                    searchHistory.add(query);
                }
                SearchResult search = searchCategories(query, page, sort,
                        requestedCategories(params, category));
                items = search.items;
                hasMore = search.hasMore;
                searchCompleted = true;
            } else if ("favorites".equals(kind)) {
                items = favoritesStore.items();
            } else if ("history".equals(kind)) {
                items = historyStore.items();
            } else {
                return error(Status.BAD_REQUEST,
                        context.getString(R.string.error_load_category));
            }
        } catch (Exception exception) {
            return error(Status.OK, localizedError(exception));
        }
        if (!searchCompleted && !"favorites".equals(kind) && !"history".equals(kind)
                && !"top".equals(kind)) {
            hasMore = items.size() >= PAGE_SIZE;
        }
        return json(new WebListResponse(toWebItems(favoriteEnricher.enrich(items, false)),
                hasMore));
    }

    private Response details(Map<String, String> params) {
        long id = parseInt(param(params, "id", "0"));
        if (id <= 0) {
            return error(Status.BAD_REQUEST, context.getString(R.string.error_invalid_link));
        }
        String url = TorrentJsonCodec.buildDetailUrl(id, RutorParser.getSelectedBaseUrl());
        try {
            TorrentDetails source = new RutorParser().getDetails(id);
            WebTorrentDetails result = new WebTorrentDetails();
            result.id = id;
            result.title = source.getTitle();
            result.description = proxyDescriptionImages(source.getDescription(), url);
            result.posterUrl = source.getPosterUrl();
            result.originalPosterUrl = source.getPosterUrl();
            result.hasMagnet = !TextUtils.isEmpty(source.getMagnetUrl());
            List<TorrentItem> self = favoriteEnricher.enrich(
                    new ArrayList<>(Collections.singletonList(TorrentItem.fromDetails(source, id))),
                    false);
            result.favorite = self.get(0).isFavorite();
            result.size = source.getSize();
            result.added = source.getAdded();
            result.seeds = source.getSeeds();
            result.leechers = source.getLeechers();
            result.rating = source.getRating();
            result.related = toWebItems(favoriteEnricher.enrich(
                    new ArrayList<>(source.getRelatedTorrents()), false));
            List<WebComment> comments = new ArrayList<>();
            for (TorrentComment comment : source.getComments()) {
                WebComment target = new WebComment();
                target.author = comment.getAuthor();
                target.date = comment.getDate();
                target.rating = comment.getRating();
                target.text = comment.getText();
                comments.add(target);
            }
            result.comments = comments;
            return json(result);
        } catch (Exception exception) {
            return error(Status.OK, localizedError(exception));
        }
    }

    /** Keeps the app's own sanitized HTML, but routes its images through the local
     *  proxy so the phone never fetches external hosts directly. */
    static String proxyDescriptionImages(String description, String baseUrl) {
        if (TextUtils.isEmpty(description)) {
            return "";
        }
        org.jsoup.nodes.Document document =
                org.jsoup.Jsoup.parseBodyFragment(description, baseUrl);
        for (org.jsoup.nodes.Element image : document.select("img[src]")) {
            String absolute = image.absUrl("src");
            if (TextUtils.isEmpty(absolute)) {
                absolute = image.attr("src");
            }
            String encoded;
            try {
                encoded = java.net.URLEncoder.encode(absolute, "UTF-8");
            } catch (java.io.UnsupportedEncodingException exception) {
                encoded = absolute;
            }
            image.attr("src", "api/image?url=" + encoded);
        }
        return document.body().html();
    }

    private Response image(Map<String, String> params) {
        String url = param(params, "url", "");
        Uri uri = Uri.parse(url);
        String scheme = uri.getScheme();
        String host = uri.getHost();
        if (TextUtils.isEmpty(url) || (!"http".equalsIgnoreCase(scheme)
                && !"https".equalsIgnoreCase(scheme)) || TextUtils.isEmpty(host)
                || !allowedImageHost(host.toLowerCase(Locale.US))) {
            return error(Status.BAD_REQUEST, context.getString(R.string.error_invalid_link));
        }
        Request request = new Request.Builder().url(url)
                .header("User-Agent", Constants.POSTER_USER_AGENT).build();
        try (okhttp3.Response response = NetworkClient.getInstance(context)
                .newCall(request, IMAGE_TIMEOUT_MS).execute()) {
            if (!response.isSuccessful() || response.body() == null) {
                return error(Status.BAD_REQUEST, context.getString(R.string.error_load_details));
            }
            byte[] bytes = response.body().bytes();
            String contentType = response.header("Content-Type", "image/jpeg");
            int separator = contentType.indexOf(';');
            if (separator > 0) {
                contentType = contentType.substring(0, separator);
            }
            if (!contentType.toLowerCase(Locale.US).startsWith("image/")) {
                contentType = "image/jpeg";
            }
            return NanoHTTPD.newFixedLengthResponse(Status.OK, contentType,
                    new java.io.ByteArrayInputStream(bytes), bytes.length);
        } catch (Exception exception) {
            return error(Status.BAD_REQUEST, localizedError(exception));
        }
    }

    /** Posters come from many hosts; only local/private targets are rejected. */
    private boolean allowedImageHost(String host) {
        if (TextUtils.isEmpty(host) || "localhost".equals(host) || host.endsWith(".local")) {
            return false;
        }
        try {
            InetAddress address = InetAddress.getByName(host);
            if (address.isLoopbackAddress() || address.isSiteLocalAddress()
                    || address.isLinkLocalAddress() || address.isAnyLocalAddress()) {
                return false;
            }
            if (address instanceof Inet6Address) {
                byte[] bytes = address.getAddress();
                if ((bytes[0] & 0xFE) == 0xFC) {
                    return false;
                }
            }
            return true;
        } catch (Exception exception) {
            return false;
        }
    }

    private static List<WebTorrentItem> toWebItems(List<TorrentItem> items) {
        List<WebTorrentItem> result = new ArrayList<>();
        for (TorrentItem item : items) {
            result.add(new WebTorrentItem(item.getTorrentId(), safe(item.getTitle()),
                    safe(item.getSize()), safe(item.getSeeds()), safe(item.getLeechers()),
                    safe(item.getPosterUrl()), item.isFavorite()));
        }
        return result;
    }

    private TorrentItem parseItem(String json, String rawId) {
        if (TextUtils.isEmpty(json)) {
            return null;
        }
        try {
            WebItemRequest request = gson.fromJson("{\"item\":" + json + "}",
                    WebItemRequest.class);
            if (request == null || request.item == null) {
                return null;
            }
            long id = parseInt(param(Collections.singletonMap("id", rawId), "id", "0"));
            if (id <= 0) {
                id = request.id > 0 ? request.id : request.item.id;
            }
            if (id <= 0) {
                return null;
            }
            WebTorrentItem parsed = request.item;
            return new TorrentItem(safe(parsed.title), safe(parsed.size),
                    safe(parsed.seeds), safe(parsed.leechers), id, safe(parsed.posterUrl));
        } catch (Exception exception) {
            return null;
        }
    }

    private String localizedError(Exception exception) {
        if (exception instanceof RutorParser.RutorException) {
            int messageRes = ((RutorParser.RutorException) exception).kind.messageRes;
            return context.getString(messageRes);
        }
        return context.getString(R.string.network_error);
    }

    private String sortLabel(TorrentSort sort) {
        switch (sort) {
            case NEWEST_ASC:
                return context.getString(R.string.sort_oldest);
            case SEEDERS:
                return context.getString(R.string.sort_seeders);
            case LEECHERS:
                return context.getString(R.string.sort_leechers);
            case SIZE_DESC:
                return context.getString(R.string.sort_size_desc);
            case SIZE_ASC:
                return context.getString(R.string.sort_size_asc);
            default:
                return context.getString(R.string.sort_newest);
        }
    }

    private Response asset(String name, String mimeType) {
        try (InputStream input = context.getAssets().open(name);
             ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = input.read(buffer)) > 0) {
                output.write(buffer, 0, read);
            }
            return NanoHTTPD.newFixedLengthResponse(Status.OK, mimeType,
                    new String(output.toByteArray(), StandardCharsets.UTF_8));
        } catch (IOException exception) {
            return error(Status.NOT_FOUND, context.getString(R.string.error_load_list));
        }
    }

    private Response json(Object value) {
        return NanoHTTPD.newFixedLengthResponse(Status.OK,
                "application/json; charset=utf-8", gson.toJson(value));
    }

    private Response error(Status status, String message) {
        return NanoHTTPD.newFixedLengthResponse(status,
                "application/json; charset=utf-8", gson.toJson(new WebError(message)));
    }

    private static String param(Map<String, String> params, String key, String fallback) {
        String value = params.get(key);
        return value == null ? fallback : value;
    }

    private static int parseInt(String value) {
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException exception) {
            return 0;
        }
    }

    private static String safe(String value) {
        return value == null ? "" : value;
    }
}
