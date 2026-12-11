package com.github.dimzon.rutorushka.tv.tv;

import android.annotation.SuppressLint;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.os.Build;
import android.provider.BaseColumns;
import android.util.Log;

import androidx.annotation.RequiresApi;
import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;
import androidx.tvprovider.media.tv.PreviewChannel;
import androidx.tvprovider.media.tv.PreviewChannelHelper;
import androidx.tvprovider.media.tv.PreviewProgram;
import androidx.tvprovider.media.tv.TvContractCompat;
import androidx.tvprovider.media.tv.WatchNextProgram;

import com.bumptech.glide.Glide;
import com.bumptech.glide.request.target.SimpleTarget;
import com.bumptech.glide.request.target.Target;
import com.bumptech.glide.request.transition.Transition;
import com.github.dimzon.rutorushka.tv.R;
import com.github.dimzon.rutorushka.tv.data.FavoritesStore;
import com.github.dimzon.rutorushka.tv.data.HomeChannelsSettings;
import com.github.dimzon.rutorushka.tv.data.RecentlyOpenedStore;
import com.github.dimzon.rutorushka.tv.data.TorrentItem;
import com.github.dimzon.rutorushka.tv.data.TorrentJsonCodec;
import com.github.dimzon.rutorushka.tv.data.WatchHistoryStore;
import com.github.dimzon.rutorushka.tv.ui.MainActivity;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

/** Publishes local Ру-Торчик rows to the Android TV home screen. */
public final class HomeChannelsManager {
    private static final String TAG = "RutorushkaHomeChannels";
    public static final String EXTRA_HOME_ITEM = "home_item";

    private static final String CHANNEL_RECENT = "recent";
    private static final String CHANNEL_FAVORITES = "favorites";
    private static final String RETIRED_CHANNEL_MOVIES = "popular_movies";
    private static final String RETIRED_CHANNEL_SERIES = "popular_series";
    private static final String CHANNEL_HISTORY = "history";

    private static final String PREFS = "home_channels";
    private static final String CHANNEL_ID_PREFIX = "channel_";
    private static final String PROGRAM_IDS_PREFIX = "programs_";
    private static final String KEY_BROWSABLE_CHANNEL_ID = "browsable_channel_id";

    private static final int MAX_PROGRAMS = 12;
    private static final int MAX_LEGACY_RECOMMENDATIONS = 20;
    private static final int LEGACY_NOTIFICATION_BASE = 28000;
    private static final int LOGO_SIZE = 256;
    private static final int LEGACY_POSTER_WIDTH = 320;
    private static final int LEGACY_POSTER_HEIGHT = 480;
    private static final String LEGACY_CHANNEL_ID = "rutorushka_recommendations";

    // TVProvider 1.0.0 exposes this value through its column contract.
    @SuppressLint("RestrictedApi")
    private static final int POSTER_ART_ASPECT_RATIO =
            TvContractCompat.PreviewProgramColumns.ASPECT_RATIO_MOVIE_POSTER;

    private static final Object SYNC_LOCK = new Object();

    private final Context appContext;
    private final ContentResolver contentResolver;
    private final SharedPreferences preferences;
    private final FavoritesStore favoritesStore;
    private final WatchHistoryStore historyStore;
    private final RecentlyOpenedStore recentlyOpenedStore;
    private final ExecutorService executor;
    private final AtomicInteger legacyGeneration = new AtomicInteger();
    private final List<Target<Bitmap>> legacyTargets =
            Collections.synchronizedList(new ArrayList<Target<Bitmap>>());

    public HomeChannelsManager(Context context) {
        if (context == null) {
            throw new IllegalArgumentException("context is required");
        }
        Context applicationContext = context.getApplicationContext();
        this.appContext = applicationContext != null ? applicationContext : context;
        this.contentResolver = appContext.getContentResolver();
        this.preferences = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        this.favoritesStore = new FavoritesStore(appContext);
        this.historyStore = new WatchHistoryStore(appContext);
        this.recentlyOpenedStore = new RecentlyOpenedStore(appContext);
        this.executor = Executors.newSingleThreadExecutor(new ThreadFactory() {
            @Override
            public Thread newThread(Runnable runnable) {
                Thread thread = new Thread(runnable, "RutorushkaHomeChannels");
                thread.setDaemon(true);
                return thread;
            }
        });
    }

    /** Queues a serialized home-channel refresh. */
    public void syncAsync() {
        try {
            executor.execute(new Runnable() {
                @Override
                public void run() {
                    syncLocalChannels();
                }
            });
        } catch (RejectedExecutionException exception) {
            Log.w(TAG, "Home-channel refresh was rejected", exception);
        }
    }

    /**
     * Rebuilds all rows synchronously. Calls are serialized across manager instances.
     * Missing provider access is treated as an unavailable integration, not an app failure.
     */
    public void syncLocalChannels() {
        synchronized (SYNC_LOCK) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    removeRetiredChannels();
                    if (!HomeChannelsSettings.isEnabled(appContext)) {
                        clearPublishedRows();
                        return;
                    }
                } else if (!HomeChannelsSettings.isEnabled(appContext)) {
                    clearLegacyRecommendations();
                    return;
                }
                List<HomeRow> rows = buildRows();
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    syncPreviewChannels(rows);
                } else {
                    syncLegacyRecommendations(rows);
                }
            } catch (SecurityException exception) {
                Log.w(TAG, "Android TV home integration is not permitted", exception);
            } catch (RuntimeException exception) {
                Log.w(TAG, "Android TV home integration is unavailable", exception);
            }
        }
    }

    /** Schedules a refresh after the caller persists an opened item. */
    public void syncOpenedItem(TorrentItem item) {
        if (item != null) {
            syncAsync();
        }
    }

    /**
     * Adds or replaces an item in Watch Next. Duplicate rows owned by this package are removed.
     * This is a no-op below API 26 or when the TV provider is unavailable.
     */
    public void syncWatchNext(TorrentItem item) {
        if (item == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.O
                || !HomeChannelsSettings.isEnabled(appContext)) {
            return;
        }
        try {
            syncWatchNextInternal(item);
        } catch (SecurityException exception) {
            Log.w(TAG, "Watch Next is not permitted", exception);
        } catch (RuntimeException exception) {
            Log.w(TAG, "Unable to update Watch Next", exception);
        }
    }

    /** Queues the Watch Next update so TV-provider latency never delays playback. */
    public void syncWatchNextAsync(final TorrentItem item) {
        if (item == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return;
        }
        try {
            executor.execute(() -> syncWatchNext(item));
        } catch (RuntimeException ignored) {
            // The manager is shutting down with its activity.
        }
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private void clearPublishedRows() {
        removeChannelRow(CHANNEL_RECENT);
        removeChannelRow(CHANNEL_FAVORITES);
        removeChannelRow(CHANNEL_HISTORY);
        deleteOwnedWatchNextPrograms();
        preferences.edit().remove(KEY_BROWSABLE_CHANNEL_ID).apply();
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private void removeChannelRow(String rowKey) {
        long channelId = preferences.getLong(CHANNEL_ID_PREFIX + rowKey, -1);
        if (channelId <= 0) {
            preferences.edit()
                    .remove(CHANNEL_ID_PREFIX + rowKey)
                    .remove(PROGRAM_IDS_PREFIX + rowKey)
                    .apply();
            return;
        }
        try {
            deleteAllChannelPrograms(channelId, rowKey);
            contentResolver.delete(TvContractCompat.buildChannelUri(channelId), null, null);
        } catch (SecurityException exception) {
            Log.w(TAG, "Cannot remove home channel " + rowKey, exception);
            return;
        } catch (RuntimeException exception) {
            Log.w(TAG, "Cannot remove home channel " + rowKey, exception);
            return;
        }
        SharedPreferences.Editor editor = preferences.edit()
                .remove(CHANNEL_ID_PREFIX + rowKey)
                .remove(PROGRAM_IDS_PREFIX + rowKey);
        if (preferences.getLong(KEY_BROWSABLE_CHANNEL_ID, -1) == channelId) {
            editor.remove(KEY_BROWSABLE_CHANNEL_ID);
        }
        editor.apply();
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private void deleteOwnedWatchNextPrograms() {
        List<Long> duplicateIds = new ArrayList<>();
        Cursor cursor = null;
        try {
            cursor = contentResolver.query(
                    TvContractCompat.WatchNextPrograms.CONTENT_URI,
                    new String[]{
                            BaseColumns._ID,
                            TvContractCompat.BaseTvColumns.COLUMN_PACKAGE_NAME
                    },
                    null, null, null);
            if (cursor != null) {
                int idIndex = cursor.getColumnIndexOrThrow(BaseColumns._ID);
                int packageIndex = cursor.getColumnIndex(
                        TvContractCompat.BaseTvColumns.COLUMN_PACKAGE_NAME);
                while (cursor.moveToNext()) {
                    boolean owned = packageIndex < 0
                            || appContext.getPackageName().equals(cursor.getString(packageIndex));
                    if (owned) {
                        duplicateIds.add(cursor.getLong(idIndex));
                    }
                }
            }
        } finally {
            if (cursor != null) {
                cursor.close();
            }
        }
        for (long programId : duplicateIds) {
            contentResolver.delete(TvContractCompat.buildWatchNextProgramUri(programId),
                    null, null);
        }
    }

    private void clearLegacyRecommendations() {
        NotificationManager notificationManager =
                (NotificationManager) appContext.getSystemService(Context.NOTIFICATION_SERVICE);
        legacyGeneration.incrementAndGet();
        clearLegacyTargets();
        if (notificationManager == null) {
            return;
        }
        for (int index = 0; index < MAX_LEGACY_RECOMMENDATIONS; index++) {
            notificationManager.cancel(LEGACY_NOTIFICATION_BASE + index);
        }
    }

    private List<HomeRow> buildRows() {
        List<HomeRow> rows = new ArrayList<>(3);
        rows.add(new HomeRow(CHANNEL_RECENT, appContext.getString(R.string.channel_recently_opened),
                recentlyOpenedStore.items(MAX_PROGRAMS)));
        rows.add(new HomeRow(CHANNEL_FAVORITES, appContext.getString(R.string.channel_favorites),
                favoritesStore.items(MAX_PROGRAMS)));
        rows.add(new HomeRow(CHANNEL_HISTORY, appContext.getString(R.string.channel_watch_history),
                historyStore.items(MAX_PROGRAMS)));
        return rows;
    }

    private static List<TorrentItem> limitAndDedupe(List<TorrentItem> items) {
        List<TorrentItem> result = new ArrayList<>();
        if (items == null) {
            return result;
        }
        Set<Long> seenIds = new HashSet<>();
        for (TorrentItem item : items) {
            if (item == null || result.size() >= MAX_PROGRAMS) {
                continue;
            }
            try {
                if (item.getTorrentId() > 0 && seenIds.add(item.getTorrentId())) {
                    result.add(item);
                }
            } catch (IllegalArgumentException ignored) {
                // Invalid entries cannot be published or deduplicated.
            }
        }
        return result;
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private void removeRetiredChannels() {
        removeRetiredChannel(RETIRED_CHANNEL_MOVIES);
        removeRetiredChannel(RETIRED_CHANNEL_SERIES);
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private void removeRetiredChannel(String rowKey) {
        long channelId = preferences.getLong(CHANNEL_ID_PREFIX + rowKey, -1);
        if (channelId <= 0) {
            preferences.edit().remove(PROGRAM_IDS_PREFIX + rowKey).apply();
            return;
        }
        try {
            deleteAllChannelPrograms(channelId, rowKey);
            contentResolver.delete(TvContractCompat.buildChannelUri(channelId), null, null);
        } catch (SecurityException exception) {
            Log.w(TAG, "Cannot remove retired channel " + rowKey, exception);
            return;
        } catch (RuntimeException exception) {
            Log.w(TAG, "Cannot remove retired channel " + rowKey, exception);
            return;
        }
        SharedPreferences.Editor editor = preferences.edit()
                .remove(CHANNEL_ID_PREFIX + rowKey)
                .remove(PROGRAM_IDS_PREFIX + rowKey);
        if (preferences.getLong(KEY_BROWSABLE_CHANNEL_ID, -1) == channelId) {
            editor.remove(KEY_BROWSABLE_CHANNEL_ID);
        }
        editor.apply();
    }

    @RequiresApi(Build.VERSION_CODES.O)
    @SuppressLint("RestrictedApi")
    private void syncPreviewChannels(List<HomeRow> rows) {
        PreviewChannelHelper helper = new PreviewChannelHelper(appContext);
        Bitmap logo = channelLogo();
        long firstNonemptyChannelId = -1;

        for (HomeRow row : rows) {
            try {
                long channelId = resolveStoredChannelId(row.key);
                if (channelId <= 0) {
                    PreviewChannel channel = new PreviewChannel.Builder()
                            .setDisplayName(row.title)
                            .setInternalProviderId(row.key)
                            .setAppLinkIntent(MainActivity.createMainIntent(appContext))
                            .setLogo(logo)
                            .build();
                    channelId = helper.publishChannel(channel);
                    if (channelId > 0) {
                        preferences.edit().putLong(CHANNEL_ID_PREFIX + row.key, channelId).apply();
                    }
                }
                if (channelId <= 0) {
                    Log.w(TAG, "Could not publish channel " + row.key);
                    continue;
                }

                if (firstNonemptyChannelId <= 0 && !row.items.isEmpty()) {
                    firstNonemptyChannelId = channelId;
                }

                deleteAllChannelPrograms(channelId, row.key);
                List<Long> programIds = new ArrayList<>();
                for (int index = 0; index < row.items.size(); index++) {
                    TorrentItem item = row.items.get(index);
                    PreviewProgram program = new PreviewProgram.Builder()
                            .setChannelId(channelId)
                            .setType(TvContractCompat.PreviewProgramColumns.TYPE_MOVIE)
                            .setTitle(item.getTitle())
                            .setDescription(itemDescription(item))
                            .setPosterArtUri(posterUri(item))
                            .setPosterArtAspectRatio(POSTER_ART_ASPECT_RATIO)
                            .setAvailability(TvContractCompat.PreviewProgramColumns.AVAILABILITY_AVAILABLE)
                            .setSearchable(true)
                            .setLive(false)
                            .setIntentUri(Uri.parse(homeItemIntent(item)
                                    .toUri(Intent.URI_INTENT_SCHEME)))
                                    .setInternalProviderId(Long.toString(item.getTorrentId()))
                            .setWeight(MAX_PROGRAMS - index)
                            .build();
                    Uri programUri = contentResolver.insert(
                            TvContractCompat.buildPreviewProgramsUriForChannel(channelId),
                            program.toContentValues());
                    if (programUri != null) {
                        programIds.add(ContentUris.parseId(programUri));
                    }
                }
                storeProgramIds(row.key, programIds);
            } catch (SecurityException exception) {
                Log.w(TAG, "Cannot update channel " + row.key, exception);
            } catch (IOException exception) {
                Log.w(TAG, "Cannot publish channel " + row.key, exception);
            } catch (RuntimeException exception) {
                Log.w(TAG, "Cannot update channel " + row.key, exception);
            }
        }

        if (firstNonemptyChannelId > 0) {
            long requestedChannelId = preferences.getLong(KEY_BROWSABLE_CHANNEL_ID, -1);
            if (requestedChannelId != firstNonemptyChannelId) {
                try {
                    TvContractCompat.requestChannelBrowsable(appContext, firstNonemptyChannelId);
                    preferences.edit().putLong(KEY_BROWSABLE_CHANNEL_ID, firstNonemptyChannelId)
                            .apply();
                } catch (SecurityException exception) {
                    Log.w(TAG, "Cannot request a browsable channel", exception);
                } catch (RuntimeException exception) {
                    Log.w(TAG, "Cannot request a browsable channel", exception);
                }
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private long resolveStoredChannelId(String rowKey) {
        long channelId = preferences.getLong(CHANNEL_ID_PREFIX + rowKey, -1);
        if (channelId <= 0) {
            return -1;
        }
        Cursor cursor = null;
        try {
            cursor = contentResolver.query(
                    TvContractCompat.buildChannelUri(channelId),
                    new String[]{
                            BaseColumns._ID,
                            TvContractCompat.BaseTvColumns.COLUMN_PACKAGE_NAME,
                            TvContractCompat.Channels.COLUMN_INTERNAL_PROVIDER_ID
                    },
                    null,
                    null,
                    null);
            if (cursor != null && cursor.moveToFirst()) {
                int packageIndex = cursor.getColumnIndex(
                        TvContractCompat.BaseTvColumns.COLUMN_PACKAGE_NAME);
                int providerIdIndex = cursor.getColumnIndex(
                        TvContractCompat.Channels.COLUMN_INTERNAL_PROVIDER_ID);
                boolean owned = packageIndex < 0
                        || appContext.getPackageName().equals(cursor.getString(packageIndex));
                String providerId = providerIdIndex < 0 ? null
                        : cursor.getString(providerIdIndex);
                if (owned && rowKey.equals(providerId)) {
                    return channelId;
                }
            }
        } finally {
            if (cursor != null) {
                cursor.close();
            }
        }
        return -1;
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private void deleteAllChannelPrograms(long channelId, String rowKey) {
        int deleted = contentResolver.delete(
                TvContractCompat.buildPreviewProgramsUriForChannel(channelId), null, null);
        if (deleted >= 0) {
            return;
        }
        // Only providers reporting bulk-delete failure need the legacy per-ID fallback.
        for (long programId : storedProgramIds(rowKey)) {
            contentResolver.delete(TvContractCompat.buildPreviewProgramUri(programId), null, null);
        }
    }

    private List<Long> storedProgramIds(String rowKey) {
        List<Long> result = new ArrayList<>();
        String stored = preferences.getString(PROGRAM_IDS_PREFIX + rowKey, "");
        if (stored == null || stored.length() == 0) {
            return result;
        }
        String[] values = stored.split(",");
        for (String value : values) {
            try {
                result.add(Long.parseLong(value));
            } catch (NumberFormatException ignored) {
                // Ignore malformed preferences left by an older release.
            }
        }
        return result;
    }

    private void storeProgramIds(String rowKey, List<Long> programIds) {
        StringBuilder stored = new StringBuilder();
        for (Long programId : programIds) {
            if (stored.length() > 0) {
                stored.append(',');
            }
            stored.append(programId.longValue());
        }
        preferences.edit().putString(PROGRAM_IDS_PREFIX + rowKey, stored.toString()).apply();
    }

    @RequiresApi(Build.VERSION_CODES.O)
    @SuppressLint("RestrictedApi")
    private void syncWatchNextInternal(TorrentItem item) {
        final long torrentId = item.getTorrentId();
        if (torrentId <= 0) {
            return;
        }
        String providerId = Long.toString(torrentId);

        List<Long> duplicateIds = new ArrayList<>();
        Cursor cursor = null;
        try {
            // TVProvider does not support arbitrary selections on all devices, so query the
            // table and match internal_provider_id in memory while restricting deletion to this app.
            cursor = contentResolver.query(
                    TvContractCompat.WatchNextPrograms.CONTENT_URI,
                    new String[]{
                            BaseColumns._ID,
                            TvContractCompat.BaseTvColumns.COLUMN_PACKAGE_NAME,
                            TvContractCompat.PreviewProgramColumns.COLUMN_INTERNAL_PROVIDER_ID
                    },
                    null,
                    null,
                    null);
            if (cursor != null) {
                int idIndex = cursor.getColumnIndexOrThrow(BaseColumns._ID);
                int packageIndex = cursor.getColumnIndex(
                        TvContractCompat.BaseTvColumns.COLUMN_PACKAGE_NAME);
                int providerIdIndex = cursor.getColumnIndexOrThrow(
                        TvContractCompat.PreviewProgramColumns.COLUMN_INTERNAL_PROVIDER_ID);
                while (cursor.moveToNext()) {
                    boolean owned = packageIndex < 0
                            || appContext.getPackageName().equals(cursor.getString(packageIndex));
                    String storedProviderId = cursor.getString(providerIdIndex);
                    if (owned && providerId.equals(storedProviderId)) {
                        duplicateIds.add(cursor.getLong(idIndex));
                    }
                }
            }
        } finally {
            if (cursor != null) {
                cursor.close();
            }
        }
        for (long duplicateId : duplicateIds) {
            contentResolver.delete(TvContractCompat.buildWatchNextProgramUri(duplicateId),
                    null, null);
        }

        WatchNextProgram program = new WatchNextProgram.Builder()
                .setType(TvContractCompat.PreviewProgramColumns.TYPE_MOVIE)
                .setTitle(item.getTitle())
                .setDescription(itemDescription(item))
                .setPosterArtUri(posterUri(item))
                .setPosterArtAspectRatio(POSTER_ART_ASPECT_RATIO)
                .setAvailability(TvContractCompat.PreviewProgramColumns.AVAILABILITY_AVAILABLE)
                .setSearchable(true)
                .setLive(false)
                .setIntentUri(Uri.parse(homeItemIntent(item).toUri(Intent.URI_INTENT_SCHEME)))
                .setInternalProviderId(providerId)
                .setWatchNextType(TvContractCompat.WatchNextPrograms.WATCH_NEXT_TYPE_CONTINUE)
                .setLastEngagementTimeUtcMillis(System.currentTimeMillis())
                .setLastPlaybackPositionMillis(0)
                .build();
        Uri programUri = contentResolver.insert(TvContractCompat.WatchNextPrograms.CONTENT_URI,
                program.toContentValues());
        if (programUri == null) {
            Log.w(TAG, "Watch Next insertion failed");
        }
    }

    private void syncLegacyRecommendations(List<HomeRow> rows) {
        final NotificationManager notificationManager =
                (NotificationManager) appContext.getSystemService(Context.NOTIFICATION_SERVICE);
        if (notificationManager == null) {
            return;
        }

        final int generation = legacyGeneration.incrementAndGet();
        clearLegacyTargets();
        for (int index = 0; index < MAX_LEGACY_RECOMMENDATIONS; index++) {
            notificationManager.cancel(LEGACY_NOTIFICATION_BASE + index);
        }

        List<TorrentItem> recommendations = new ArrayList<>();
        Set<Long> seenIds = new HashSet<>();
        for (HomeRow row : rows) {
            for (TorrentItem item : row.items) {
                if (recommendations.size() >= MAX_LEGACY_RECOMMENDATIONS) {
                    break;
                }
                try {
                    if (item.getTorrentId() > 0 && seenIds.add(item.getTorrentId())) {
                        recommendations.add(item);
                    }
                } catch (IllegalArgumentException ignored) {
                    // Home rows already filter invalid entries.
                }
            }
            if (recommendations.size() >= MAX_LEGACY_RECOMMENDATIONS) {
                break;
            }
        }

        for (int index = 0; index < recommendations.size(); index++) {
            final TorrentItem item = recommendations.get(index);
            final int notificationId = LEGACY_NOTIFICATION_BASE + index;
            String posterUrl = item.getPosterUrl();
            if (!isHttpPoster(posterUrl)) {
                postLegacyNotification(notificationManager, notificationId, item,
                        fallbackPoster(), generation);
                continue;
            }

            final SimpleTarget<Bitmap> target = new SimpleTarget<Bitmap>(
                    LEGACY_POSTER_WIDTH, LEGACY_POSTER_HEIGHT) {
                @Override
                public void onResourceReady(Bitmap resource,
                        Transition<? super Bitmap> transition) {
                    if (resource != null) {
                        postLegacyNotification(notificationManager, notificationId, item,
                                resource, generation);
                    } else {
                        onLoadFailed(null);
                    }
                }

                @Override
                public void onLoadFailed(Drawable errorDrawable) {
                    postLegacyNotification(notificationManager, notificationId, item,
                            fallbackPoster(), generation);
                }
            };
            legacyTargets.add(target);
            try {
                Glide.with(appContext)
                        .asBitmap()
                        .load(posterUrl)
                        .into(target);
            } catch (RuntimeException exception) {
                legacyTargets.remove(target);
                Log.w(TAG, "Unable to load recommendation poster", exception);
                postLegacyNotification(notificationManager, notificationId, item,
                        fallbackPoster(), generation);
            }
        }
    }

    private void clearLegacyTargets() {
        List<Target<Bitmap>> targets;
        synchronized (legacyTargets) {
            targets = new ArrayList<>(legacyTargets);
            legacyTargets.clear();
        }
        for (Target<Bitmap> target : targets) {
            try {
                Glide.with(appContext).clear(target);
            } catch (RuntimeException exception) {
                Log.w(TAG, "Unable to clear an old recommendation poster", exception);
            }
        }
    }

    // This path is reachable only below API 26, before POST_NOTIFICATIONS exists.
    @SuppressLint({"MissingPermission", "NotificationPermission"})
    private void postLegacyNotification(NotificationManager notificationManager,
            int notificationId, TorrentItem item, Bitmap poster, int generation) {
        if (generation != legacyGeneration.get()) {
            return;
        }
        try {
            int pendingIntentFlags = PendingIntent.FLAG_UPDATE_CURRENT
                    | PendingIntent.FLAG_IMMUTABLE;
            PendingIntent contentIntent = PendingIntent.getActivity(
                    appContext,
                    notificationId,
                    homeItemIntent(item),
                    pendingIntentFlags);
            NotificationCompat.Builder builder = new NotificationCompat.Builder(
                    appContext, LEGACY_CHANNEL_ID)
                    .setSmallIcon(R.mipmap.ic_launcher)
                    .setLargeIcon(poster)
                    .setStyle(new NotificationCompat.BigPictureStyle().bigPicture(poster))
                    .setContentTitle(item.getTitle())
                    .setContentText(itemDescription(item))
                    .setContentIntent(contentIntent)
                    .setCategory(NotificationCompat.CATEGORY_RECOMMENDATION)
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setOngoing(true)
                    .setAutoCancel(false)
                    .setLocalOnly(true);
            notificationManager.notify(notificationId, builder.build());
        } catch (SecurityException exception) {
            Log.w(TAG, "Recommendation notification is not permitted", exception);
        } catch (RuntimeException exception) {
            Log.w(TAG, "Unable to post recommendation notification", exception);
        }
    }

    private Intent homeItemIntent(TorrentItem item) {
        return MainActivity.createHomeItemIntent(appContext, item);
    }

    private static boolean isHttpPoster(String posterUrl) {
        if (posterUrl == null) {
            return false;
        }
        String trimmed = posterUrl.trim();
        return trimmed.regionMatches(true, 0, "http://", 0, 7)
                || trimmed.regionMatches(true, 0, "https://", 0, 8);
    }

    private Uri posterUri(TorrentItem item) {
        String posterUrl = item.getPosterUrl();
        if (isHttpPoster(posterUrl)) {
            return Uri.parse(posterUrl.trim());
        }
        return Uri.parse("android.resource://" + appContext.getPackageName() + "/"
                + R.drawable.tv_banner);
    }

    private String itemDescription(TorrentItem item) {
        String size = item.getSize();
        if (size == null || size.trim().length() == 0) {
            return appContext.getString(R.string.app_name);
        }
        return size.trim();
    }

    private Bitmap channelLogo() {
        Drawable drawable = ContextCompat.getDrawable(appContext, R.mipmap.ic_launcher);
        if (drawable != null) {
            Bitmap bitmap = Bitmap.createBitmap(LOGO_SIZE, LOGO_SIZE, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(bitmap);
            drawable.setBounds(0, 0, LOGO_SIZE, LOGO_SIZE);
            drawable.draw(canvas);
            return bitmap;
        }
        Bitmap fallback = BitmapFactory.decodeResource(appContext.getResources(),
                R.drawable.tv_banner);
        if (fallback == null) {
            return Bitmap.createBitmap(LOGO_SIZE, LOGO_SIZE, Bitmap.Config.ARGB_8888);
        }
        return scaleBitmap(fallback, LOGO_SIZE, LOGO_SIZE);
    }

    private Bitmap fallbackPoster() {
        Bitmap fallback = BitmapFactory.decodeResource(appContext.getResources(),
                R.drawable.tv_banner);
        if (fallback == null) {
            return Bitmap.createBitmap(LEGACY_POSTER_WIDTH, LEGACY_POSTER_HEIGHT,
                    Bitmap.Config.ARGB_8888);
        }
        return fallback;
    }

    private static Bitmap scaleBitmap(Bitmap source, int width, int height) {
        if (source.getWidth() == width && source.getHeight() == height) {
            return source;
        }
        return Bitmap.createScaledBitmap(source, width, height, true);
    }

    private static final class HomeRow {
        final String key;
        final String title;
        final List<TorrentItem> items;

        HomeRow(String key, String title, List<TorrentItem> items) {
            this.key = key;
            this.title = title;
            this.items = limitAndDedupe(items);
        }
    }
}
