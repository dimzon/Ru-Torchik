package com.github.dimzon.rutorushka.tv.ui;

import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.os.Bundle;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.text.HtmlCompat;

import com.bumptech.glide.Glide;
import com.bumptech.glide.load.DataSource;
import com.bumptech.glide.load.engine.GlideException;
import com.bumptech.glide.load.model.GlideUrl;
import com.bumptech.glide.load.model.LazyHeaders;
import com.bumptech.glide.request.RequestListener;
import com.bumptech.glide.request.RequestOptions;
import com.bumptech.glide.request.target.Target;
import com.github.dimzon.rutorushka.tv.R;
import com.github.dimzon.rutorushka.tv.data.FavoriteEnricher;
import com.github.dimzon.rutorushka.tv.data.FavoritesStore;
import com.github.dimzon.rutorushka.tv.data.NetworkClient;
import com.github.dimzon.rutorushka.tv.data.PlaybackSettings;
import com.github.dimzon.rutorushka.tv.tv.HomeChannelsManager;
import com.github.dimzon.rutorushka.tv.data.RutorParser;
import com.github.dimzon.rutorushka.tv.data.TorrentComment;
import com.github.dimzon.rutorushka.tv.data.TorrentDetails;
import com.github.dimzon.rutorushka.tv.data.TorrentItem;
import com.github.dimzon.rutorushka.tv.data.TorrentJsonCodec;
import com.github.dimzon.rutorushka.tv.data.TorrentStoreRepository;
import com.github.dimzon.rutorushka.tv.data.WatchHistoryStore;
import com.github.dimzon.rutorushka.tv.databinding.ActivityDetailsBinding;
import com.github.dimzon.rutorushka.tv.databinding.ItemCommentBinding;
import com.github.dimzon.rutorushka.tv.utils.Constants;

import okhttp3.Request;
import okhttp3.Response;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

public final class DetailsActivity extends FullscreenActivity {
    public static final String TORRENT_ID = "torrent_id";
    public static final String TORRENT_TITLE = "torrent_title";
    public static final String TORRENT_SIZE = "torrent_size";
    public static final String TORRENT_SEEDS = "torrent_seeds";
    public static final String TORRENT_LEECHERS = "torrent_leechers";
    public static final String EXTRA_AUTOPLAY = "extra_autoplay";

    private static final String STATE_AUTOPLAY_STARTED = "autoplay_started";
    private static final int POSTER_TIMEOUT_MS = 120000;
    private static final int POSTER_CHECK_TIMEOUT_MS = 4000;

    private final RutorParser parser = new RutorParser();
    private final ExecutorService executor = Executors.newSingleThreadExecutor();

    private ActivityDetailsBinding binding;
    private FavoritesStore favoritesStore;
    private FavoriteEnricher favoriteEnricher;
    private WatchHistoryStore watchHistoryStore;
    private HomeChannelsManager homeChannelsManager;
    private TorrentStoreRepository torrentStoreRepository;
    private TorrentItem currentItem;
    private TorrentDetails currentDetails;
    private final AppearanceState.Listener appearanceListener = (scale, fontType) -> {
        if (binding != null && !isFinishing() && !isDestroyed()) {
            UiApplier.INSTANCE.refreshAll();
        }
    };
    private int loadGeneration;
    private int detailsSection = SECTION_DESCRIPTION;
    private boolean autoplayRequested;
    private boolean autoplayStarted;
    private boolean watchLaunchPending;

    private static final int SECTION_DESCRIPTION = 0;
    private static final int SECTION_RELATED = 1;
    private static final int SECTION_COMMENTS = 2;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE);
        binding = ActivityDetailsBinding.inflate(getLayoutInflater());
        setContentView(binding.getRoot());
        if (getSupportActionBar() != null) {
            getSupportActionBar().hide();
        }

        favoritesStore = new FavoritesStore(this);
        favoriteEnricher = new FavoriteEnricher(this);
        watchHistoryStore = new WatchHistoryStore(this);
        homeChannelsManager = new HomeChannelsManager(this);
        torrentStoreRepository = TorrentStoreRepository.getInstance(this);

        binding.favoriteButton.setOnClickListener(v -> toggleFavorite());
        binding.watchButton.setOnClickListener(v -> openInTorrServeFromCurrentItem());
        binding.tabDescription.setOnClickListener(v -> showDetailsSection(SECTION_DESCRIPTION));
        binding.tabRelated.setOnClickListener(v -> showDetailsSection(SECTION_RELATED));
        binding.tabComments.setOnClickListener(v -> showDetailsSection(SECTION_COMMENTS));
        configureSectionScrollKeys();
        // ScrollView re-enables focusability in its own constructor, clobbering the XML
        // value; an invisible focused scroll swallowed D-pad navigation on the details card.
        binding.detailsScroll.setFocusable(false);
        binding.detailsScroll.setFocusableInTouchMode(false);

        autoplayStarted = savedInstanceState != null
                && savedInstanceState.getBoolean(STATE_AUTOPLAY_STARTED, false);
        autoplayRequested = getIntent().getBooleanExtra(EXTRA_AUTOPLAY, false)
                && !autoplayStarted;

        long torrentId = getIntent().getLongExtra(TORRENT_ID, 0);
        if (torrentId <= 0) {
            finish();
            return;
        }
        TorrentItem initial = new TorrentItem(
                valueOrEmpty(getIntent().getStringExtra(TORRENT_TITLE)),
                valueOrEmpty(getIntent().getStringExtra(TORRENT_SIZE)),
                valueOrEmpty(getIntent().getStringExtra(TORRENT_SEEDS)),
                valueOrEmpty(getIntent().getStringExtra(TORRENT_LEECHERS)),
                torrentId, "");
        currentItem = initial;
        updateFavoriteButton();
        binding.detailsTitle.setText(initial.getTitle());
        renderMeta(initial.getSize(), "", initial.getSeeds(), initial.getLeechers());
        binding.favoriteButton.setEnabled(false);
        binding.watchButton.setEnabled(false);
        loadDetails(torrentId, initial);
    }

    public static Intent createIntent(Context context, TorrentItem item, boolean homeItem) {
        Intent intent = new Intent(context, DetailsActivity.class);
        intent.putExtra(TORRENT_ID, item.getTorrentId());
        intent.putExtra(TORRENT_TITLE, item.getTitle());
        intent.putExtra(TORRENT_SIZE, item.getSize());
        intent.putExtra(TORRENT_SEEDS, item.getSeeds());
        intent.putExtra(TORRENT_LEECHERS, item.getLeechers());
        if (homeItem) {
            intent.putExtra(MainActivity.EXTRA_HOME_ITEM, true);
        }
        return intent;
    }

    private static String detailUrl(long torrentId) {
        return TorrentJsonCodec.buildDetailUrl(torrentId, RutorParser.getSelectedBaseUrl());
    }

    private void loadDetails(long torrentId, @Nullable TorrentItem initialItem) {
        if (torrentId <= 0) {
            return;
        }
        final int generation = ++loadGeneration;
        currentItem = initialItem;
        currentDetails = null;
        if (initialItem != null && !TextUtils.isEmpty(initialItem.getTitle())) {
            binding.detailsTitle.setText(initialItem.getTitle());
        }
        binding.favoriteButton.setEnabled(false);
        binding.watchButton.setEnabled(false);
        binding.tabComments.setText(R.string.comments);
        showDetailsSection(SECTION_DESCRIPTION);
        Glide.with(this).clear(binding.detailsPoster);
        Glide.with(this).clear(binding.kinopoiskBadge);
        binding.detailsPoster.setImageDrawable(null);
        binding.kinopoiskBadge.setImageDrawable(null);
        try {
            executor.execute(() -> {
                TorrentDetails details;
                try {
                    details = parser.getDetails(torrentId);
                } catch (Exception exception) {
                    postDetailsError(generation, exception);
                    return;
                }
                runOnUiThread(() -> {
                    if (!isCurrentLoad(generation)) {
                        return;
                    }
                    renderDetails(torrentId, initialItem, details, generation);
                });
            });
        } catch (RejectedExecutionException ignored) {
            // The activity is already being destroyed.
        }
    }

    private void renderDetails(long torrentId, @Nullable TorrentItem initialItem,
                               TorrentDetails details, int generation) {
        String url = detailUrl(torrentId);
        TorrentItem item = initialItem == null ? new TorrentItem() : initialItem;
        if (!TextUtils.isEmpty(details.getTitle())) {
            item.setTitle(details.getTitle());
        }
        item.setTorrentId(torrentId);
        item.setPosterUrl(details.getPosterUrl());
        item.setOriginalPosterUrl(details.getPosterUrl());
        item.setMagnetUrl(details.getMagnetUrl());
        item.setKinopoiskPosterUrl(details.getKinopoiskPosterUrl());
        item.setKinopoiskBadgeUrl(details.getKinopoiskBadgeUrl());
        item.setRutorRating(details.getRating());
        if (!details.getSize().isEmpty()) {
            item.setSize(details.getSize());
        }
        if (!details.getSeeds().isEmpty()) {
            item.setSeeds(details.getSeeds());
        }
        if (!details.getLeechers().isEmpty()) {
            item.setLeechers(details.getLeechers());
        }
        currentItem = item;
        currentDetails = details;

        refreshStoredSnapshots(item, details);
        updateFavoriteButton();
        binding.favoriteButton.setEnabled(true);
        binding.detailsTitle.setText(details.getTitle());
        renderMeta(item.getSize(), details.getAdded(), item.getSeeds(), item.getLeechers());
        String description = details.getDescription();
        if (TextUtils.isEmpty(RutorParser.sanitizeDescriptionHtml(description))) {
            binding.detailsDescription.setText(getString(R.string.description_missing));
        } else {
            binding.detailsDescription.setText(HtmlCompat.fromHtml(
                    RutorParser.sanitizeDescriptionHtml(description),
                    HtmlCompat.FROM_HTML_MODE_COMPACT));
        }
        UiApplier.INSTANCE.bind(binding.detailsDescription);
        renderRatings(details.getKinopoiskBadgeUrl(), details.getRating(), url);
        renderRelatedTorrents(details.getRelatedTorrents());
        renderComments(details.getComments());
        loadPoster(details.getPosterUrl(), details.getKinopoiskPosterUrl(), url, generation);

        boolean hasMagnet = !TextUtils.isEmpty(details.getMagnetUrl());
        binding.watchButton.setEnabled(hasMagnet);
        if (binding.watchButton.isEnabled()) {
            binding.watchButton.requestFocus();
        } else if (binding.favoriteButton.isEnabled()) {
            binding.favoriteButton.requestFocus();
        }
        if (autoplayRequested && !autoplayStarted && hasMagnet) {
            autoplayStarted = true;
            openInTorrServeFromCurrentItem();
        }
    }

    private void renderMeta(String size, String added, String seeds, String leechers) {
        binding.detailsSize.setText(size);
        binding.detailsSize.setVisibility(TextUtils.isEmpty(size) ? View.GONE : View.VISIBLE);
        binding.detailsAdded.setText(added);
        binding.detailsAdded.setVisibility(TextUtils.isEmpty(added) ? View.GONE : View.VISIBLE);
        binding.detailsSeeds.setText(TextUtils.isEmpty(seeds)
                ? "" : getString(R.string.seed_count, seeds));
        binding.detailsSeeds.setVisibility(TextUtils.isEmpty(seeds) ? View.GONE : View.VISIBLE);
        binding.detailsLeechers.setText(TextUtils.isEmpty(leechers)
                ? "" : getString(R.string.leech_count, leechers));
        binding.detailsLeechers.setVisibility(
                TextUtils.isEmpty(leechers) ? View.GONE : View.VISIBLE);
        binding.detailsMeta.setVisibility(!TextUtils.isEmpty(size) || !TextUtils.isEmpty(added)
                || !TextUtils.isEmpty(seeds) || !TextUtils.isEmpty(leechers)
                ? View.VISIBLE : View.GONE);
    }

    /** Refreshes stored snapshots of this torrent and of the related releases in every collection. */
    private void refreshStoredSnapshots(TorrentItem item, TorrentDetails details) {
        List<TorrentItem> fresh = new ArrayList<>(details.getRelatedTorrents());
        fresh.add(item);
        int refreshed = torrentStoreRepository.updateIfPresentInAllCollections(fresh);
        if (refreshed > 0) {
            homeChannelsManager.syncAsync();
        }
    }

    private void postDetailsError(int generation, Exception exception) {
        android.util.Log.e("RutorushkaLoad", "Details load failed", exception);
        runOnUiThread(() -> {
            if (!isCurrentLoad(generation) || isFinishing() || isDestroyed()) {
                return;
            }
            UiToast.show(this, userMessage(this, exception), Toast.LENGTH_LONG);
            if (currentItem != null) {
                binding.favoriteButton.setEnabled(true);
                binding.favoriteButton.requestFocus();
            }
        });
    }

    /** Localizes parser/network errors; raw cause details are appended when present. */
    private static String userMessage(Context context, Exception exception) {
        if (exception instanceof RutorParser.RutorException) {
            RutorParser.RutorException rutorException =
                    (RutorParser.RutorException) exception;
            String base = context.getString(rutorException.kind.messageRes);
            return rutorException.detailMessage.isEmpty()
                    ? base : base + ": " + rutorException.detailMessage;
        }
        String message = exception.getMessage();
        return TextUtils.isEmpty(message)
                ? context.getString(R.string.network_error) : message;
    }

    private boolean isCurrentLoad(int generation) {
        return generation == loadGeneration && !isFinishing() && !isDestroyed();
    }

    /** Swaps the description/related/comments sections and highlights the active tab. */
    private void showDetailsSection(int section) {
        detailsSection = section;
        binding.detailsDescriptionSection.setVisibility(
                section == SECTION_DESCRIPTION ? View.VISIBLE : View.GONE);
        binding.detailsRelatedSection.setVisibility(
                section == SECTION_RELATED ? View.VISIBLE : View.GONE);
        binding.detailsCommentsSection.setVisibility(
                section == SECTION_COMMENTS ? View.VISIBLE : View.GONE);
        binding.tabDescription.setActivated(section == SECTION_DESCRIPTION);
        binding.tabRelated.setActivated(section == SECTION_RELATED);
        binding.tabComments.setActivated(section == SECTION_COMMENTS);
        binding.detailsScroll.scrollTo(0, 0);
    }

    private void renderRelatedTorrents(@Nullable List<TorrentItem> items) {
        binding.relatedContainer.removeAllViews();
        boolean hasRelated = items != null && !items.isEmpty();
        binding.relatedTitle.setVisibility(hasRelated ? View.VISIBLE : View.GONE);
        if (!hasRelated) {
            return;
        }
        List<TorrentItem> related = favoriteEnricher.enrich(new ArrayList<>(items), false);
        for (TorrentItem item : related) {
            TorrentRowView row = new TorrentRowView(this);
            row.bind(item, null,
                    v -> loadDetails(item.getTorrentId(), item), null);
            binding.relatedContainer.addView(row);
        }
    }

    private void renderComments(@Nullable List<TorrentComment> comments) {
        binding.commentsContainer.removeAllViews();
        int count = comments == null ? 0 : comments.size();
        binding.tabComments.setText(count == 0
                ? getString(R.string.comments) : getString(R.string.comments_with_count, count));
        if (count == 0) {
            binding.commentsMissing.setVisibility(View.VISIBLE);
            return;
        }
        binding.commentsMissing.setVisibility(View.GONE);
        for (int index = 0; index < count; index++) {
            if (index > 0) {
                binding.commentsContainer.addView(makeCommentDivider());
            }
            TorrentComment comment = comments.get(index);
            ItemCommentBinding row = ItemCommentBinding.inflate(
                    getLayoutInflater(), binding.commentsContainer, false);
            row.commentAuthor.setText(comment.getAuthor());
            row.commentDate.setText(comment.getDate());
            boolean hasRating = !TextUtils.isEmpty(comment.getRating());
            row.commentRating.setText(comment.getRating());
            row.commentSepRating.setVisibility(hasRating ? View.VISIBLE : View.GONE);
            row.commentText.setText(HtmlCompat.fromHtml(
                    RutorParser.sanitizeDescriptionHtml(comment.getText()),
                    HtmlCompat.FROM_HTML_MODE_COMPACT));
            UiApplier.INSTANCE.bind(row.getRoot());
            binding.commentsContainer.addView(row.getRoot());
        }
    }

    /** Thin themed line separating neighboring comments. */
    private View makeCommentDivider() {
        View divider = new View(this);
        TypedValue color = new TypedValue();
        boolean resolved = getTheme().resolveAttribute(R.attr.uiDivider, color, true);
        divider.setBackgroundColor(resolved ? color.data : 0x33FFFFFF);
        float density = getResources().getDisplayMetrics().density;
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, Math.round(density)));
        int gap = Math.round(12 * density);
        params.topMargin = gap;
        params.bottomMargin = gap;
        divider.setLayoutParams(params);
        UiApplier.INSTANCE.bind(divider);
        return divider;
    }

    private void configureSectionScrollKeys() {
        // The description/comments sections contain no focusable views and the
        // ScrollView itself is not focusable, so D-pad up/down must scroll from
        // whichever tab-row button currently holds focus (watch, favorite, or a
        // tab). Related rows are focusable: there the event must fall through
        // so focus moves to the rows and the ScrollView follows focus.
        View.OnKeyListener listener = (v, keyCode, event) -> {
            if (keyCode != KeyEvent.KEYCODE_DPAD_UP && keyCode != KeyEvent.KEYCODE_DPAD_DOWN) {
                return false;
            }
            if (event.getAction() == KeyEvent.ACTION_UP) {
                return true;
            }
            if (event.getAction() != KeyEvent.ACTION_DOWN) {
                return false;
            }
            if (event.getRepeatCount() > 0) {
                return true;
            }
            if (detailsSection == SECTION_RELATED) {
                return false;
            }
            return keyCode == KeyEvent.KEYCODE_DPAD_DOWN
                    ? scrollDescriptionDown() : scrollDescriptionUp();
        };
        binding.watchButton.setOnKeyListener(listener);
        binding.favoriteButton.setOnKeyListener(listener);
        binding.tabDescription.setOnKeyListener(listener);
        binding.tabRelated.setOnKeyListener(listener);
        binding.tabComments.setOnKeyListener(listener);
    }

    private boolean scrollDescriptionDown() {
        ScrollView scroll = binding.detailsScroll;
        View content = scroll.getChildAt(0);
        if (content == null) {
            return false;
        }
        int maxScroll = Math.max(0, content.getHeight() - scroll.getHeight()
                - scroll.getPaddingBottom() - scroll.getPaddingTop());
        if (scroll.getScrollY() >= maxScroll) {
            return false;
        }
        int delta = descriptionScrollDelta();
        scroll.smoothScrollTo(0, Math.min(maxScroll, scroll.getScrollY() + delta));
        return true;
    }

    private boolean scrollDescriptionUp() {
        ScrollView scroll = binding.detailsScroll;
        if (scroll.getScrollY() <= 0) {
            return false;
        }
        scroll.smoothScrollTo(0, Math.max(0, scroll.getScrollY() - descriptionScrollDelta()));
        return true;
    }

    private int descriptionScrollDelta() {
        return Math.max(1, Math.round(Math.max(1, binding.detailsScroll.getHeight()) * 0.45f));
    }

    private void toggleFavorite() {
        if (currentItem == null) {
            return;
        }
        final boolean added;
        try {
            added = favoritesStore.toggle(currentItem);
        } catch (RuntimeException exception) {
            showLocalStoreError(exception);
            return;
        }
        updateFavoriteButton();
        UiToast.show(this, getString(added ? R.string.favorite_added : R.string.favorite_removed),
                Toast.LENGTH_SHORT);
        homeChannelsManager.syncAsync();
    }

    private void showLocalStoreError(RuntimeException exception) {
        android.util.Log.e("RutorushkaStore", "Local store operation failed", exception);
        UiToast.show(this, getString(R.string.local_store_error), Toast.LENGTH_SHORT);
    }

    private void updateFavoriteButton() {
        if (currentItem == null) {
            return;
        }
        boolean favorite = false;
        try {
            favorite = favoritesStore.contains(currentItem);
        } catch (RuntimeException exception) {
            android.util.Log.e("RutorushkaStore", "Favorite lookup failed", exception);
        }
        binding.favoriteButton.setActivated(favorite);
        binding.favoriteButton.setImageResource(favorite
                ? R.drawable.ic_watch_later_remove : R.drawable.ic_watch_later_add);
        binding.favoriteButton.setContentDescription(getString(
                favorite ? R.string.remove_favorite : R.string.add_favorite));
    }

    private void renderRatings(String badgeUrl, String rating, String detailUrl) {
        boolean hasBadge = !TextUtils.isEmpty(badgeUrl);
        boolean hasRating = !TextUtils.isEmpty(rating);
        binding.ratingContainer.setVisibility(hasBadge || hasRating ? View.VISIBLE : View.GONE);
        binding.kinopoiskBadge.setVisibility(hasBadge ? View.VISIBLE : View.GONE);
        binding.rutorRating.setVisibility(hasRating ? View.VISIBLE : View.GONE);
        binding.rutorRating.setText(hasRating ? getString(R.string.rutor_rating, rating) : "");
        if (hasBadge) {
            Glide.with(this)
                    .load(new GlideUrl(badgeUrl, posterHeaders(detailUrl)))
                    .apply(new RequestOptions().timeoutOf(POSTER_TIMEOUT_MS))
                    .into(binding.kinopoiskBadge);
        }
    }

    private void loadPoster(String posterUrl, String fallbackUrl, String detailUrl, int generation) {
        if (TextUtils.isEmpty(posterUrl)) {
            loadFallbackPoster(fallbackUrl, detailUrl, generation);
            return;
        }
        Glide.with(this)
                .load(new GlideUrl(posterUrl, posterHeaders(detailUrl)))
                .apply(new RequestOptions()
                        .placeholder(R.drawable.bg_poster_frame)
                        .error(R.drawable.bg_poster_frame)
                        .timeoutOf(POSTER_TIMEOUT_MS))
                .listener(new RequestListener<Drawable>() {
                    @Override
                    public boolean onLoadFailed(@Nullable GlideException e, @Nullable Object model,
                                                @NonNull Target<Drawable> target,
                                                boolean isFirstResource) {
                        if (isCurrentLoad(generation)) {
                            binding.detailsPoster.post(() ->
                                    loadFallbackPoster(fallbackUrl, detailUrl, generation));
                        }
                        return true;
                    }

                    @Override
                    public boolean onResourceReady(@NonNull Drawable resource, @Nullable Object model,
                                                    @NonNull Target<Drawable> target,
                                                    @NonNull DataSource dataSource,
                                                    boolean isFirstResource) {
                        return false;
                    }
                })
                .into(binding.detailsPoster);
    }

    private void loadFallbackPoster(String fallbackUrl, String detailUrl, int generation) {
        if (!isCurrentLoad(generation) || TextUtils.isEmpty(fallbackUrl)) {
            return;
        }
        Glide.with(this)
                .load(new GlideUrl(fallbackUrl, posterHeaders(detailUrl)))
                .apply(new RequestOptions()
                        .placeholder(R.drawable.bg_poster_frame)
                        .error(R.drawable.bg_poster_frame)
                        .timeoutOf(POSTER_TIMEOUT_MS))
                .into(binding.detailsPoster);
    }

    private static LazyHeaders posterHeaders(String detailUrl) {
        String referer = RutorParser.asciiHeaderValue(detailUrl);
        LazyHeaders.Builder headers = new LazyHeaders.Builder()
                .addHeader("User-Agent", Constants.POSTER_USER_AGENT);
        if (referer != null) {
            headers.addHeader("Referer", referer);
        }
        return headers.build();
    }

    private void openInTorrServeFromCurrentItem() {
        if (watchLaunchPending) {
            return;
        }
        if (currentItem == null || currentDetails == null
                || TextUtils.isEmpty(currentDetails.getMagnetUrl())) {
            return;
        }
        final String magnetUrl = currentDetails.getMagnetUrl();
        // Fail fast instead of spending seconds on the poster probe when nothing can play it.
        if (!hasMagnetHandler(magnetUrl)) {
            UiToast.show(this, getString(R.string.torrserve_missing), Toast.LENGTH_LONG);
            return;
        }
        watchLaunchPending = true;
        final int generation = loadGeneration;
        final TorrentItem item = currentItem;
        final String title = currentDetails.getTitle();
        final String originalPosterUrl = item.getOriginalPosterUrl();
        final String kinopoiskPosterUrl = item.getKinopoiskPosterUrl();

        try {
            watchHistoryStore.add(item);
        } catch (RuntimeException exception) {
            showLocalStoreError(exception);
        }
        homeChannelsManager.syncAsync();
        try {
            executor.execute(() -> {
                String posterUrl = selectTorrServePosterUrl(originalPosterUrl,
                        kinopoiskPosterUrl, detailUrl(item.getTorrentId()));
                runOnUiThread(() -> {
                    watchLaunchPending = false;
                    if (!isCurrentLoad(generation)) {
                        return;
                    }
                    launchTorrServe(magnetUrl, title, posterUrl);
                });
                // Watch Next talks to the TV provider and must not delay playback.
                homeChannelsManager.syncWatchNextAsync(item);
            });
        } catch (RejectedExecutionException exception) {
            watchLaunchPending = false;
            UiToast.show(this, getString(R.string.torrserve_missing), Toast.LENGTH_LONG);
        }
    }

    public void openInTorrServe(String magnetUrl, String title,
                                String originalPosterUrl, String kinopoiskPosterUrl) {
        if (watchLaunchPending || TextUtils.isEmpty(magnetUrl) || currentItem == null) {
            return;
        }
        watchLaunchPending = true;
        final int generation = loadGeneration;
        final String detailUrl = detailUrl(currentItem.getTorrentId());
        try {
            executor.execute(() -> {
                String posterUrl = selectTorrServePosterUrl(originalPosterUrl,
                        kinopoiskPosterUrl, detailUrl);
                runOnUiThread(() -> {
                    watchLaunchPending = false;
                    if (isCurrentLoad(generation)) {
                        launchTorrServe(magnetUrl, title, posterUrl);
                    }
                });
            });
        } catch (RejectedExecutionException exception) {
            watchLaunchPending = false;
            UiToast.show(this, getString(R.string.torrserve_missing), Toast.LENGTH_LONG);
        }
    }

    private String selectTorrServePosterUrl(String originalPosterUrl,
                                            String kinopoiskPosterUrl, String detailUrl) {
        if (!TextUtils.isEmpty(kinopoiskPosterUrl)
                && isUsableKinopoiskPoster(kinopoiskPosterUrl, detailUrl)) {
            return kinopoiskPosterUrl;
        }
        return TextUtils.isEmpty(originalPosterUrl) ? null : originalPosterUrl;
    }

    private boolean isUsableKinopoiskPoster(String posterUrl, String detailUrl) {
        Request.Builder request = new Request.Builder()
                .url(posterUrl)
                .head()
                .header("User-Agent", Constants.POSTER_USER_AGENT);
        String referer = RutorParser.asciiHeaderValue(detailUrl);
        if (referer != null) {
            request.header("Referer", referer);
        }
        try (Response response = NetworkClient.getInstance(this).newCall(
                request.build(), POSTER_CHECK_TIMEOUT_MS).execute()) {
            int responseCode = response.code();
            String contentType = response.header("Content-Type");
            String finalUrl = response.request().url().toString();
            if (responseCode < 200 || responseCode >= 300) {
                return false;
            }
            if (contentType != null
                    && contentType.toLowerCase(Locale.US).startsWith("image/")) {
                return true;
            }
            String normalized = finalUrl.toLowerCase(Locale.US);
            return normalized.contains(".jpg") || normalized.contains(".jpeg")
                    || normalized.contains(".png") || normalized.contains(".webp");
        } catch (Exception exception) {
            return false;
        }
    }

    private void launchTorrServe(String magnetUrl, String title, @Nullable String posterUrl) {
        String displayTitle = getString(R.string.app_name) + " — " + title;
        String poster = posterUrl == null ? "" : posterUrl;
        if (PlaybackSettings.preferTorrServe(this)) {
            if (startMagnetIntent(viewIntent(magnetUrl, displayTitle, poster,
                    Constants.TORRSERVE_PACKAGE))) {
                return;
            }
        }
        // No preference for TorrServe (or it failed): let any magnet handler respond.
        if (startMagnetIntent(viewIntent(magnetUrl, displayTitle, poster, null))) {
            return;
        }
        UiToast.show(this, getString(R.string.torrserve_missing), Toast.LENGTH_LONG);
    }

    /** True when the preferred player or any other magnet handler can be resolved. */
    private boolean hasMagnetHandler(String magnetUrl) {
        if (PlaybackSettings.preferTorrServe(this)) {
            Intent preferred = viewIntent(magnetUrl, "", "", Constants.TORRSERVE_PACKAGE);
            if (getPackageManager().resolveActivity(preferred, 0) != null) {
                return true;
            }
        }
        return getPackageManager().resolveActivity(
                viewIntent(magnetUrl, "", "", null), 0) != null;
    }

    /**
     * Starts a magnet intent when the system has a matching activity. resolveActivity is checked
     * explicitly so a missing handler always produces the app toast on every OEM/API level.
     */
    private boolean startMagnetIntent(Intent intent) {
        try {
            if (getPackageManager().resolveActivity(intent, 0) == null) {
                return false;
            }
            startActivity(intent);
            return true;
        } catch (Exception exception) {
            android.util.Log.w("RutorushkaPlayback", "Magnet handler launch failed", exception);
            return false;
        }
    }

    private static Intent viewIntent(String magnetUrl, String title, String poster,
                                     String packageName) {
        Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(magnetUrl));
        if (packageName != null) {
            intent.setPackage(packageName);
        }
        intent.putExtra("title", title);
        intent.putExtra("poster", poster);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        return intent;
    }

    @Override
    protected void onResume() {
        super.onResume();
        watchLaunchPending = false;
        AppearanceState.INSTANCE.addListener(appearanceListener);
    }

    @Override
    protected void onPause() {
        AppearanceState.INSTANCE.removeListener(appearanceListener);
        super.onPause();
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putBoolean(STATE_AUTOPLAY_STARTED, autoplayStarted);
    }

    @Override
    protected void onDestroy() {
        loadGeneration++;
        executor.shutdownNow();
        if (binding != null) {
            Glide.with(getApplicationContext()).clear(binding.detailsPoster);
            Glide.with(getApplicationContext()).clear(binding.kinopoiskBadge);
        }
        super.onDestroy();
    }

    private static String valueOrEmpty(String value) {
        return value == null ? "" : value;
    }
}
