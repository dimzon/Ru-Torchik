package com.github.dimzon.rutorushka.tv.ui;

import android.Manifest;
import android.animation.ObjectAnimator;
import android.app.Activity;
import android.app.Dialog;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.text.TextUtils;
import android.util.Log;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.view.animation.LinearInterpolator;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatDelegate;
import androidx.core.content.ContextCompat;
import androidx.core.content.FileProvider;
import androidx.core.os.LocaleListCompat;
import androidx.fragment.app.Fragment;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.github.dimzon.rutorushka.tv.BuildConfig;
import com.github.dimzon.rutorushka.tv.R;
import com.github.dimzon.rutorushka.tv.data.CrashReporter;
import com.github.dimzon.rutorushka.tv.data.DiagnosticLog;
import com.github.dimzon.rutorushka.tv.data.FavoriteEnricher;
import com.github.dimzon.rutorushka.tv.data.FavoritesStore;
import com.github.dimzon.rutorushka.tv.data.GithubAccess;
import com.github.dimzon.rutorushka.tv.data.NetworkBootstrap;
import com.github.dimzon.rutorushka.tv.data.NetworkClient;
import com.github.dimzon.rutorushka.tv.data.NetworkSettings;
import com.github.dimzon.rutorushka.tv.data.StartupNetworkCheck;
import com.github.dimzon.rutorushka.tv.tv.HomeChannelsManager;
import com.github.dimzon.rutorushka.tv.data.RecentlyOpenedStore;
import com.github.dimzon.rutorushka.tv.data.HomeChannelsSettings;
import com.github.dimzon.rutorushka.tv.data.PlaybackSettings;
import com.github.dimzon.rutorushka.tv.data.RutorParser;
import com.github.dimzon.rutorushka.tv.data.SearchHistoryStore;
import com.github.dimzon.rutorushka.tv.data.TorrentDatabaseHelper;
import com.github.dimzon.rutorushka.tv.data.TorrentItem;
import com.github.dimzon.rutorushka.tv.data.TorrentSort;
import com.github.dimzon.rutorushka.tv.data.TorrentStoreRepository;
import com.github.dimzon.rutorushka.tv.data.UpdateChecker;
import com.github.dimzon.rutorushka.tv.data.WatchHistoryStore;
import com.github.dimzon.rutorushka.tv.databinding.DialogSettingsBinding;
import com.github.dimzon.rutorushka.tv.databinding.FragmentMainBinding;
import com.github.dimzon.rutorushka.tv.databinding.ItemCategoryBinding;
import com.github.dimzon.rutorushka.tv.web.WebRemoteSettings;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

public final class MainFragment extends Fragment {
    private static final int LOAD_MORE_THRESHOLD = 3;
    private static final String PREFS_UI = "main_ui";
    private static final String PREF_SORT = "torrent_sort";
    private static final String PREF_SEARCH_SORT = "torrent_sort_search";
    private static final String STATE_SECTION = "section";
    private static final String STATE_QUERY = "query";
    private static final String STATE_SETTINGS = "settings";
    private static final String STATE_STARTUP = "startup";
    private static final String STATE_PROBLEM = "network_problem";
    private static final String STATE_PROBLEM_MODE = "network_problem_mode";
    private static final String TAG = "RutorushkaMain";
    private static final TorrentSort[] SORTS = {
            TorrentSort.SEEDERS, TorrentSort.NEWEST_DESC, TorrentSort.NEWEST_ASC,
            TorrentSort.LEECHERS, TorrentSort.SIZE_DESC, TorrentSort.SIZE_ASC
    };

    private final RutorParser parser = new RutorParser();
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final ExecutorService localExecutor = Executors.newSingleThreadExecutor();
    private final ActivityResultLauncher<Intent> voiceSearchLauncher =
            registerForActivityResult(new ActivityResultContracts.StartActivityForResult(),
                    this::handleVoiceSearchResult);
    private final ActivityResultLauncher<String> microphonePermissionLauncher =
            registerForActivityResult(new ActivityResultContracts.RequestPermission(), granted -> {
                if (granted) {
                    // Re-run the availability check: the in-app recognizer may be unavailable
                    // even when permission has just been granted.
                    launchVoiceSearch();
                } else {
                    showToast(R.string.voice_search_unavailable);
                }
            });
    @Nullable
    private SpeechRecognizer speechRecognizer;

    private FragmentMainBinding binding;
    private boolean settingsVisible;
    private int torrentVisibilityBeforeSettings;
    private int emptyVisibilityBeforeSettings;
    private int pageVisibilityBeforeSettings;
    private int searchVisibilityBeforeSettings;
    private int pendingEmptyStateMessage = -1;
    @Nullable
    private DialogSettingsBinding settingsBinding;
    @Nullable
    private Runnable renderSettingsFont;
    @Nullable
    private Runnable renderSettingsColorScheme;
    @Nullable
    private Runnable renderSettingsLanguage;
    @Nullable
    private Runnable updateSettingsHistoryButton;
    @Nullable
    private Runnable updateSettingsRestoreSectionsButton;
    private boolean categoryPanelCollapsed;
    private boolean categoryFocusEnabled;
    private boolean reloadCurrentSectionOnEnter;
    private int lastFocusedTorrentPosition;
    private boolean pendingContentFocus;
    private boolean contentReadyForSection;
    /** True while the settled section is still fetching its first page. */
    private boolean contentLoadPending;
    private int categoryPanelExpandedWidth;
    @Nullable
    private ObjectAnimator contentLoadingAnimator;
    private final ViewTreeObserver.OnGlobalFocusChangeListener focusChangeListener =
            this::onGlobalFocusChanged;
    private final List<Dialog> shownDialogs = new ArrayList<>();
    private CategoryAdapter categoryAdapter;
    private TorrentListAdapter torrentAdapter;
    private SectionState sectionState;
    private final List<RutorSection> visibleSections = new ArrayList<>();
    private boolean sectionMoveMode;
    @Nullable
    private RutorSection movingSection;
    @Nullable
    private RutorSection pendingMoveSection;
    @Nullable
    private RutorSection pendingHideSection;
    private FavoritesStore favoritesStore;
    private FavoriteEnricher favoriteEnricher;
    private WatchHistoryStore watchHistoryStore;
    /** Rail focus settle time before the focused section starts loading. */
    private static final long SECTION_FOCUS_SETTLE_DELAY_MS = 200;
    @Nullable
    private Runnable pendingFocusLoad;
    /** Decoded store snapshots; dropped whenever the underlying data may have changed. */
    @Nullable
    private volatile List<TorrentItem> favoritesCache;
    @Nullable
    private volatile List<TorrentItem> historyCache;
    private RecentlyOpenedStore recentlyOpenedStore;
    private SearchHistoryStore searchHistoryStore;
    private final List<String> searchHistoryCache = new ArrayList<>();
    private HomeChannelsManager homeChannelsManager;
    private TorrentStoreRepository torrentStoreRepository;

    private enum UpdateState {
        IDLE, CHECKING, UP_TO_DATE, AVAILABLE, DOWNLOADING, READY, ERROR
    }

    private final ExecutorService updateExecutor = Executors.newSingleThreadExecutor();
    private UpdateState updateState = UpdateState.IDLE;
    @Nullable
    private UpdateChecker.UpdateInfo availableUpdate;
    @Nullable
    private File downloadedUpdateFile;
    @Nullable
    private FrameLayout updateBlockOverlay;
    @Nullable
    private TextView updateBlockMessage;
    private int updateDownloadPercent = -1;
    private String updateStatusDetail = "";
    @Nullable
    private DiagnosticLog updateLog;

    private enum StartupState { IDLE, RUNNING, READY, FAILED }

    private enum ProblemBanner { NONE, GATE, RUNTIME }

    private StartupState startupState = StartupState.IDLE;
    private final AtomicBoolean startupCancel = new AtomicBoolean();
    @Nullable
    private Future<?> startupFuture;
    @Nullable
    private ObjectAnimator startupLoadingAnimator;
    @Nullable
    private Runnable startupTicker;
    private int startupGeneration;
    private long startupStartedAt;
    private int startupProgress;
    private int startupStatusRes = R.string.startup_network_message;
    private boolean networkReady;
    private ProblemBanner problemBanner = ProblemBanner.NONE;
    private int problemMessageRes;

    private RutorSection currentSection = RutorSection.KINO;
    private int nextPage = 1;
    private boolean loadingMore;
    private boolean noMorePages;
    private String currentQuery = "";
    private TorrentSort searchSort = TorrentSort.SEEDERS;
    private final AppearanceState.Listener appearanceListener = (scale, fontType) -> {
        if (binding == null) {
            return;
        }
        UiApplier.INSTANCE.refreshAll();
        updateCategoryPanelWidth();
        refreshSearchHistoryAdapter();
    };
    private int loadGeneration;
    private boolean viewReady;
    private boolean firstResume = true;

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
                             @Nullable Bundle savedInstanceState) {
        binding = FragmentMainBinding.inflate(inflater, container, false);
        return binding.getRoot();
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);
        sectionState = new SectionState(requireContext());
        if (savedInstanceState == null) {
            RutorSection remembered = sectionState.remembersLastSection()
                    ? sectionState.lastSection() : null;
            currentSection = remembered == null ? RutorSection.KINO : remembered;
            if (currentSection.isSearch() || currentSection == RutorSection.SETTINGS) {
                currentSection = RutorSection.KINO;
            }
        } else {
            currentSection = RutorSection.fromString(
                    savedInstanceState.getString(STATE_SECTION));
        }
        currentQuery = savedInstanceState == null ? "" :
                nullableString(savedInstanceState.getString(STATE_QUERY));
        SharedPreferences preferences = requireContext()
                .getSharedPreferences(PREFS_UI, requireContext().MODE_PRIVATE);
        String legacySort = preferences.getString(PREF_SORT, null);
        if (legacySort != null) {
            searchSort = TorrentSort.fromString(legacySort);
            preferences.edit()
                    .putString(PREF_SEARCH_SORT, searchSort.name())
                    .remove(PREF_SORT)
                    .apply();
        } else {
            String storedSearchSort = preferences.getString(PREF_SEARCH_SORT, null);
            searchSort = storedSearchSort == null
                    ? TorrentSort.SEEDERS : TorrentSort.fromString(storedSearchSort);
        }

        favoritesStore = new FavoritesStore(requireContext());
        favoriteEnricher = new FavoriteEnricher(requireContext());
        watchHistoryStore = new WatchHistoryStore(requireContext());
        recentlyOpenedStore = new RecentlyOpenedStore(requireContext());
        searchHistoryStore = new SearchHistoryStore(requireContext());
        homeChannelsManager = new HomeChannelsManager(requireContext());
        torrentStoreRepository = TorrentStoreRepository.getInstance(requireContext());

        visibleSections.clear();
        visibleSections.addAll(sectionState.visibleSections());
        if (!visibleSections.contains(currentSection)) {
            currentSection = visibleSections.contains(RutorSection.KINO)
                    ? RutorSection.KINO : visibleSections.get(0);
        }

        setupViews();
        UiApplier.INSTANCE.bind(binding.getRoot());
        binding.getRoot().getViewTreeObserver()
                .addOnGlobalFocusChangeListener(focusChangeListener);
        categoryAdapter = new CategoryAdapter(visibleSections, this::selectSection);
        categoryAdapter.setOnSectionFocusedListener(this::selectSectionFromFocus);
        categoryAdapter.setOnSectionLongClickListener(this::showSectionMenu);
        categoryAdapter.setOnSectionKeyListener(this::onSectionKey);
        categoryAdapter.setFocusSelectionEnabled(false);
        categoryAdapter.select(currentSection);
        binding.categoryList.setLayoutManager(new LinearLayoutManager(requireContext()));
        binding.categoryList.setAdapter(categoryAdapter);
        updateCategoryPanelWidth();

        torrentAdapter = new TorrentListAdapter(this::openItem, this::onRightAction,
                this::loadMore);
        binding.torrentList.setLayoutManager(new LinearLayoutManager(requireContext()));
        binding.torrentList.setAdapter(torrentAdapter);
        binding.torrentList.addOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override
            public void onScrolled(@NonNull RecyclerView recyclerView, int dx, int dy) {
                RecyclerView.LayoutManager manager = recyclerView.getLayoutManager();
                if (!(manager instanceof LinearLayoutManager) || dy <= 0) {
                    return;
                }
                int lastVisible = ((LinearLayoutManager) manager)
                        .findLastVisibleItemPosition();
                if (lastVisible >= torrentAdapter.getItemCount() - LOAD_MORE_THRESHOLD) {
                    loadMore();
                }
            }
        });

        AppearanceState.INSTANCE.addListener(appearanceListener);
        viewReady = true;
        firstResume = true;
        categoryFocusEnabled = false;
        binding.categoryList.post(() -> {
            if (binding == null) {
                return;
            }
            categoryFocusEnabled = true;
            if (categoryAdapter != null) {
                categoryAdapter.setFocusSelectionEnabled(true);
            }
        });
        homeChannelsManager.syncAsync();
        if (savedInstanceState == null) {
            startStartupCheck();
        } else {
            StartupState restored = startupStateFrom(savedInstanceState.getString(STATE_STARTUP));
            if (restored == StartupState.READY && RutorParser.hasSelectedRoute()) {
                startupState = StartupState.READY;
                networkReady = true;
                showMainPanels();
                binding.categoryList.post(() -> {
                    if (binding != null && !currentSection.isSearch()) {
                        focusCategory(currentSection);
                    }
                });
                loadSection(currentSection, false);
            } else if (restored == StartupState.FAILED) {
                startupState = StartupState.FAILED;
                networkReady = false;
                showMainPanels();
                int problem = savedInstanceState.getInt(
                        STATE_PROBLEM, R.string.network_problem_no_mirror);
                if (problem <= 0) {
                    // onSaveInstanceState stores problemMessageRes, which is 0 while no
                    // banner is up; Bundle.getInt uses the default only for a missing key.
                    problem = R.string.network_problem_no_mirror;
                }
                ProblemBanner mode = "RUNTIME".equals(
                        savedInstanceState.getString(STATE_PROBLEM_MODE))
                        ? ProblemBanner.RUNTIME : ProblemBanner.GATE;
                showNetworkProblemBanner(problem, mode, false);
                loadLocalIfNeeded();
            } else {
                startStartupCheck();
            }
        }
        if (savedInstanceState != null && savedInstanceState.getBoolean(STATE_SETTINGS, false)) {
            binding.getRoot().post(() -> showSettingsPanel(true));
        }
    }

    private static StartupState startupStateFrom(String value) {
        if (value == null) {
            return StartupState.IDLE;
        }
        try {
            return StartupState.valueOf(value);
        } catch (IllegalArgumentException exception) {
            return StartupState.IDLE;
        }
    }

    private void startStartupCheck() {
        if (!viewReady || binding == null || startupState == StartupState.RUNNING) {
            return;
        }
        startupCancel.set(false);
        startupState = StartupState.RUNNING;
        networkReady = false;
        startupProgress = 0;
        startupStatusRes = R.string.startup_network_message;
        startupStartedAt = SystemClock.elapsedRealtime();
        final int generation = ++startupGeneration;
        showStartupOverlay();
        final Context context = requireContext().getApplicationContext();
        final NetworkClient client = NetworkClient.getInstance(context);
        try {
            startupFuture = executor.submit(() -> {
                StartupNetworkCheck.Result result;
                try {
                    result = NetworkBootstrap.run(context, client,
                            () -> startupCancel.get(),
                            done -> postStartupProgress(generation, done),
                            phase -> postStartupPhase(generation, phase));
                } catch (Throwable throwable) {
                    Log.e(TAG, "startup network check failed", throwable);
                    result = null;
                }
                postStartupResult(generation, result);
            });
        } catch (RejectedExecutionException ignored) {
            // The fragment is already being destroyed.
        }
    }

    private void showStartupOverlay() {
        if (binding == null) {
            return;
        }
        binding.categoryPanel.setVisibility(View.GONE);
        binding.contentPanel.setVisibility(View.GONE);
        binding.startupCheckPanel.setVisibility(View.VISIBLE);
        binding.startupCheckStatus.setText(startupStatusRes);
        binding.startupCheckCancel.setOnClickListener(
                v -> cancelStartupAndOpenSettings());
        startStartupAnimation();
        scheduleStartupTicker();
        binding.startupCheckCancel.requestFocus();
    }

    private void hideStartupOverlay() {
        stopStartupAnimation();
        stopStartupTicker();
        if (binding == null) {
            return;
        }
        binding.startupCheckPanel.setVisibility(View.GONE);
        showMainPanels();
    }

    private void showMainPanels() {
        if (binding == null) {
            return;
        }
        binding.categoryPanel.setVisibility(View.VISIBLE);
        binding.contentPanel.setVisibility(View.VISIBLE);
    }

    private void startStartupAnimation() {
        if (binding == null) {
            return;
        }
        stopStartupAnimation();
        startupLoadingAnimator = ObjectAnimator.ofFloat(
                binding.startupCheckIcon, View.ROTATION, 0f, 360f);
        startupLoadingAnimator.setDuration(1800);
        startupLoadingAnimator.setInterpolator(new LinearInterpolator());
        startupLoadingAnimator.setRepeatCount(ObjectAnimator.INFINITE);
        startupLoadingAnimator.start();
    }

    private void stopStartupAnimation() {
        if (startupLoadingAnimator != null) {
            startupLoadingAnimator.cancel();
            startupLoadingAnimator = null;
        }
    }

    private void scheduleStartupTicker() {
        if (binding == null) {
            return;
        }
        stopStartupTicker();
        startupTicker = new Runnable() {
            @Override
            public void run() {
                if (binding == null || startupState != StartupState.RUNNING) {
                    return;
                }
                long elapsed = (SystemClock.elapsedRealtime() - startupStartedAt) / 1000;
                if (startupProgress > 0) {
                    binding.startupCheckStatus.setText(getString(
                            R.string.startup_network_progress, startupProgress, elapsed));
                } else {
                    binding.startupCheckStatus.setText(startupStatusRes);
                }
                binding.getRoot().postDelayed(this, 1000);
            }
        };
        binding.getRoot().postDelayed(startupTicker, 1000);
    }

    private void stopStartupTicker() {
        if (binding != null && startupTicker != null) {
            binding.getRoot().removeCallbacks(startupTicker);
        }
        startupTicker = null;
    }

    private void postStartupPhase(int generation, StartupNetworkCheck.Phase phase) {
        Activity activity = getActivity();
        if (activity == null) {
            return;
        }
        activity.runOnUiThread(() -> {
            if (generation != startupGeneration || startupState != StartupState.RUNNING) {
                return;
            }
            switch (phase) {
                case SAVED:
                    startupStatusRes = R.string.startup_network_saved;
                    break;
                case SEARCH:
                    startupStatusRes = R.string.startup_network_search;
                    break;
                case DIRECT:
                    startupStatusRes = R.string.startup_network_direct;
                    break;
                case PROXY:
                    startupStatusRes = R.string.startup_network_proxy;
                    break;
            }
            if (startupProgress == 0 && binding != null) {
                binding.startupCheckStatus.setText(startupStatusRes);
            }
        });
    }

    private void postStartupProgress(int generation, int done) {
        Activity activity = getActivity();
        if (activity == null) {
            return;
        }
        activity.runOnUiThread(() -> {
            if (generation == startupGeneration && startupState == StartupState.RUNNING) {
                startupProgress = done;
            }
        });
    }

    private void postStartupResult(int generation, @Nullable StartupNetworkCheck.Result result) {
        Activity activity = getActivity();
        if (activity == null) {
            return;
        }
        activity.runOnUiThread(() -> {
            if (generation != startupGeneration || startupState != StartupState.RUNNING) {
                return;
            }
            startupFuture = null;
            hideStartupOverlay();
            StartupNetworkCheck.Result value = result == null
                    ? StartupNetworkCheck.Result.NO_MIRROR : result;
            if (value == StartupNetworkCheck.Result.READY) {
                startupState = StartupState.READY;
                networkReady = true;
                hideNetworkProblemBanner();
                showMainPanels();
                binding.categoryList.post(() -> {
                    if (binding != null && startupState == StartupState.READY
                            && !settingsVisible && !currentSection.isSearch()) {
                        focusCategory(currentSection);
                    }
                });
                loadSection(currentSection, false);
                return;
            }
            startupState = StartupState.FAILED;
            networkReady = false;
            showMainPanels();
            if (value == StartupNetworkCheck.Result.CANCELLED) {
                showNetworkProblemBanner(R.string.network_problem_interrupted,
                        ProblemBanner.GATE, false);
                openNetworkSettings(R.string.network_problem_interrupted);
                return;
            }
            int problem;
            boolean auto = false;
            if (value == StartupNetworkCheck.Result.PROXY_UNREACHABLE) {
                problem = R.string.network_problem_proxy;
            } else if (value == StartupNetworkCheck.Result.DIRECT_UNREACHABLE) {
                problem = R.string.network_problem_direct;
            } else if (value == StartupNetworkCheck.Result.MIRROR_UNREACHABLE) {
                problem = R.string.network_problem_mirror;
                auto = true;
            } else {
                problem = R.string.network_problem_no_mirror;
            }
            showNetworkProblemBanner(problem, ProblemBanner.GATE, auto);
            loadLocalIfNeeded();
        });
    }

    private void cancelStartupAndOpenSettings() {
        if (startupState != StartupState.RUNNING) {
            return;
        }
        startupCancel.set(true);
        startupGeneration++;
        Future<?> future = startupFuture;
        startupFuture = null;
        if (future != null) {
            future.cancel(true);
        }
        startupState = StartupState.FAILED;
        networkReady = false;
        hideStartupOverlay();
        showMainPanels();
        showNetworkProblemBanner(R.string.network_problem_interrupted,
                ProblemBanner.GATE, false);
        loadLocalIfNeeded();
        openNetworkSettings(R.string.network_problem_interrupted);
    }

    private void loadLocalIfNeeded() {
        if (currentSection.isFavorites() || currentSection.isHistory()) {
            loadSection(currentSection, false);
        } else {
            showEmptyState(R.string.sources_unavailable);
        }
    }

    private void onNetworkSettingsApplied() {
        if (settingsVisible) {
            hideSettingsPanel(false);
        }
        hideNetworkProblemBanner();
        networkReady = false;
        startupState = StartupState.IDLE;
        startStartupCheck();
    }

    private void openNetworkSettings(int problemRes) {
        if (!viewReady || binding == null) {
            return;
        }
        // The contextual problem banner inside settings replaces the main one while open.
        binding.networkProblemBanner.setVisibility(View.GONE);
        showSettingsPanel(true);
        binding.settingsPanel.post(() -> {
            if (settingsBinding == null || !isAdded()) {
                return;
            }
            NetworkSettingsUi.showProblem(settingsBinding, problemRes);
            NetworkSettingsUi.focusNetworkSection(settingsBinding);
        });
    }

    private void showNetworkProblemBanner(int messageRes, ProblemBanner mode,
                                          boolean autoVisible) {
        if (binding == null || messageRes == 0) {
            return;
        }
        if (messageRes == 0) {
            // A restored state can carry the "no banner" sentinel (0); setText(0) crashes.
            messageRes = R.string.network_problem_no_mirror;
        }
        if (settingsVisible) {
            NetworkSettingsUi.showProblem(settingsBinding, messageRes);
            return;
        }
        problemBanner = mode;
        problemMessageRes = messageRes;
        binding.networkProblemText.setText(messageRes);
        binding.networkProblemRetry.setText(mode == ProblemBanner.GATE
                ? R.string.network_problem_retry : R.string.runtime_retry);
        binding.networkProblemRetry.setVisibility(
                mode == ProblemBanner.RUNTIME && !networkReady ? View.GONE : View.VISIBLE);
        binding.networkProblemRetry.setOnClickListener(v -> {
            hideNetworkProblemBanner();
            if (mode == ProblemBanner.GATE) {
                startStartupCheck();
            } else {
                loadSection(currentSection, false);
            }
        });
        binding.networkProblemCheck.setVisibility(
                mode == ProblemBanner.RUNTIME ? View.VISIBLE : View.GONE);
        binding.networkProblemCheck.setOnClickListener(v -> {
            hideNetworkProblemBanner();
            startStartupCheck();
        });
        binding.networkProblemSettings.setOnClickListener(
                v -> openNetworkSettings(problemMessageRes));
        binding.networkProblemAuto.setVisibility(autoVisible ? View.VISIBLE : View.GONE);
        binding.networkProblemAuto.setOnClickListener(v -> switchToAutoMirror());
        binding.networkProblemBanner.setVisibility(View.VISIBLE);
        final View first = binding.networkProblemRetry.getVisibility() == View.VISIBLE
                ? binding.networkProblemRetry : binding.networkProblemCheck;
        binding.categoryList.setNextFocusRightId(first.getId());
        requestProblemFocus(first, 0);
    }

    private void requestProblemFocus(View target, int attempt) {
        if (binding == null || settingsVisible || problemBanner == ProblemBanner.NONE) {
            return;
        }
        if (target.requestFocus()) {
            return;
        }
        if (attempt >= 5) {
            binding.networkProblemSettings.requestFocus();
            return;
        }
        binding.getRoot().postDelayed(
                () -> requestProblemFocus(target, attempt + 1), 200);
    }

    private void hideNetworkProblemBanner() {
        problemBanner = ProblemBanner.NONE;
        problemMessageRes = 0;
        if (binding != null) {
            binding.networkProblemBanner.setVisibility(View.GONE);
            binding.categoryList.setNextFocusRightId(R.id.torrent_list);
        }
    }

    private void switchToAutoMirror() {
        Context context = requireContext();
        NetworkSettings.Config config = NetworkSettings.load(context).toBuilder()
                .preferredMirror("auto")
                .build();
        NetworkSettings.save(context, config);
        NetworkClient.getInstance(context).reload();
        hideNetworkProblemBanner();
        startStartupCheck();
    }

    private void setupViews() {
        binding.searchInput.getEditor().setText(currentQuery);
        binding.searchInput.setSuggestionAnchor(binding.searchSortValue);
        refreshSearchHistorySuggestions();
        binding.searchInput.setOnSuggestionSelectedListener((position) -> submitSearch());
        binding.searchInput.setOnEscapeListener(this::handleBackPressed);
        binding.searchInput.setOnSubmitListener(this::submitSearch);
        binding.searchInput.setKeyboardSuggestions(query -> {
            if (!isAdded()) {
                return new ArrayList<>();
            }
            Locale locale = interfaceLocale();
            String normalized = query.trim().toLowerCase(locale);
            if (normalized.isEmpty()) {
                return new ArrayList<>(searchHistoryCache.subList(
                        0, Math.min(5, searchHistoryCache.size())));
            }
            List<String> prefixMatches = new ArrayList<>();
            List<String> wordMatches = new ArrayList<>();
            List<String> containsMatches = new ArrayList<>();
            for (String item : searchHistoryCache) {
                String lower = item.toLowerCase(locale);
                if (lower.startsWith(normalized)) {
                    prefixMatches.add(item);
                } else if (startsWithWord(lower, normalized)) {
                    wordMatches.add(item);
                } else if (lower.contains(normalized)) {
                    containsMatches.add(item);
                }
                if (prefixMatches.size() == 5) {
                    break;
                }
            }
            List<String> matches = new ArrayList<>(5);
            appendMatches(matches, prefixMatches);
            appendMatches(matches, wordMatches);
            appendMatches(matches, containsMatches);
            return matches;
        });
        binding.searchInput.setOnKeyboardSuggestionSelectedListener(value -> submitSearch());
        binding.searchInput.setOnKeyboardVoiceRequestedListener(this::launchVoiceSearch);
        final ChoiceFieldView searchSortValue = binding.searchSortValue;
        final Runnable renderSearchSort = () -> searchSortValue.setChoice(R.string.sort_title,
                sortLabel(requireContext(), searchSort));
        renderSearchSort.run();
        searchSortValue.setOnClickListener(v -> NetworkSettingsUi.showChoice(this,
                R.string.sort_title, sortLabels(requireContext()),
                Arrays.asList(SORTS).indexOf(searchSort),
                which -> selectSearchSort(SORTS[which], renderSearchSort)));
        binding.searchButton.setOnClickListener(v -> submitSearch());
        binding.voiceSearchButton.setOnClickListener(v -> launchVoiceSearch());
        contentLoadingAnimator = ObjectAnimator.ofFloat(
                binding.contentLoadingIcon, View.ROTATION, 0f, 360f);
        contentLoadingAnimator.setDuration(1800L);
        contentLoadingAnimator.setRepeatCount(ObjectAnimator.INFINITE);
        contentLoadingAnimator.setInterpolator(new LinearInterpolator());
    }

    private static boolean startsWithWord(String text, String query) {
        int index = text.indexOf(query);
        while (index >= 0) {
            if (index == 0 || !Character.isLetterOrDigit(text.charAt(index - 1))) {
                return true;
            }
            index = text.indexOf(query, index + 1);
        }
        return false;
    }

    private static void appendMatches(List<String> target, List<String> source) {
        for (String value : source) {
            if (target.size() == 5) {
                return;
            }
            target.add(value);
        }
    }

    private void refreshSearchHistorySuggestions() {
        if (binding == null || searchHistoryStore == null) {
            return;
        }
        List<String> history = searchHistoryStore.items();
        searchHistoryCache.clear();
        searchHistoryCache.addAll(history);
        refreshSearchHistoryAdapter();
    }

    private void refreshSearchHistoryAdapter() {
        if (binding == null) {
            return;
        }
        AppearanceArrayAdapter adapter = new AppearanceArrayAdapter(
                requireContext(), new ArrayList<>(searchHistoryCache));
        binding.searchInput.setSuggestionsAdapter(adapter);
    }

    boolean handleBackPressed() {
        if (binding == null) {
            return false;
        }
        if (startupState == StartupState.RUNNING) {
            cancelStartupAndOpenSettings();
            return true;
        }
        if (sectionMoveMode) {
            cancelSectionMove();
            return true;
        }
        if (settingsVisible) {
            hideSettingsPanel(true);
            return true;
        }
        if (hideKeyboard()) {
            return true;
        }
        if (binding.searchInput.isSuggestionPopupShowing()) {
            binding.searchInput.dismissSuggestions();
            return true;
        }
        if (categoryPanelCollapsed) {
            expandCategoryPanel();
            focusCategory(currentSection);
            reloadCurrentSectionOnEnter = true;
            return true;
        }
        if (!isSearchUiActive()) {
            return false;
        }
        if (binding.searchInput.getVisibility() == View.VISIBLE
                && binding.searchInput.hasFocus()) {
            binding.searchInput.clearFocus();
            focusCategory(RutorSection.SEARCH);
            return true;
        }
        if (binding.searchPanel.hasFocus()) {
            // Back from the sort row or search/voice buttons returns to the text field instead
            // of falling through to the activity's double-Back exit handling.
            binding.searchInput.requestFocus();
            return true;
        }
        return false;
    }

    private boolean isSearchUiActive() {
        return binding != null && binding.searchPanel.getVisibility() == View.VISIBLE;
    }

    private void selectSection(RutorSection section) {
        cancelPendingFocusLoad();
        boolean reload = reloadCurrentSectionOnEnter && section == currentSection;
        reloadCurrentSectionOnEnter = false;
        if (section == RutorSection.SETTINGS) {
            showSettingsPanel(true);
            return;
        }
        hideSettingsPanel(false);
        if (section.isSearch()) {
            loadSection(section, false);
            focusSearchInput();
        } else if (section != currentSection) {
            loadSection(section, true);
        } else if (reload) {
            loadSection(section, true);
        } else {
            focusTorrentPosition(lastFocusedTorrentPosition);
        }
    }

    /**
     * Rail focus schedules the section load after a short settle delay: loading on every
     * crossed section (list clears, layouts, the history commit) stalled fast rail
     * navigation. Skipping through the rail moves only the highlight; the content follows
     * once the focus stops. Enter still loads immediately via {@link #selectSection}.
     */
    private void selectSectionFromFocus(RutorSection section) {
        if (!categoryFocusEnabled || sectionMoveMode) {
            return;
        }
        if (section != currentSection || section == RutorSection.SETTINGS) {
            reloadCurrentSectionOnEnter = false;
        }
        if (section == RutorSection.SETTINGS) {
            scheduleFocusLoad(section);
            return;
        }
        hideSettingsPanel(false);
        if (section != currentSection) {
            scheduleFocusLoad(section);
        } else {
            cancelPendingFocusLoad();
            categoryAdapter.select(section);
        }
    }

    private void scheduleFocusLoad(RutorSection section) {
        if (binding == null) {
            return;
        }
        cancelPendingFocusLoad();
        pendingFocusLoad = () -> {
            pendingFocusLoad = null;
            if (!viewReady || binding == null || sectionMoveMode) {
                return;
            }
            if (section == RutorSection.SETTINGS) {
                showSettingsPanel(false);
            } else if (section != currentSection) {
                loadSection(section, false);
            } else {
                categoryAdapter.select(section);
            }
        };
        binding.categoryList.postDelayed(pendingFocusLoad, SECTION_FOCUS_SETTLE_DELAY_MS);
    }

    private void cancelPendingFocusLoad() {
        if (pendingFocusLoad != null && binding != null) {
            binding.categoryList.removeCallbacks(pendingFocusLoad);
        }
        pendingFocusLoad = null;
    }

    private void showSectionMenu(RutorSection section) {
        if (binding == null || sectionState == null || sectionMoveMode
                || section == RutorSection.SETTINGS) {
            return;
        }
        reloadCurrentSectionOnEnter = false;
        boolean canHide = sectionState.canHide(section);
        boolean canMove = sectionState.canMoveUp(section) || sectionState.canMoveDown(section);
        if (!canHide && !canMove) {
            return;
        }
        final int hideIndex = canHide ? 0 : -1;
        final int moveIndex = canMove ? (canHide ? 1 : 0) : -1;
        List<Object> actions = new ArrayList<>();
        if (canHide) {
            actions.add(getString(R.string.section_menu_hide));
        }
        if (canMove) {
            actions.add(getString(R.string.section_menu_move));
        }
        ChoiceDialog.showActions(this, section.getLabelRes(), actions, () -> {
            if (pendingHideSection != null) {
                RutorSection pending = pendingHideSection;
                pendingHideSection = null;
                hideSection(pending);
            }
            if (pendingMoveSection != null) {
                RutorSection pending = pendingMoveSection;
                pendingMoveSection = null;
                beginSectionMove(pending);
            }
        }, which -> {
            if (which == hideIndex) {
                pendingHideSection = section;
            } else if (which == moveIndex) {
                pendingMoveSection = section;
            }
        });
    }

    private void beginSectionMove(RutorSection section) {
        if (section == null || section == RutorSection.SETTINGS || sectionState == null) {
            return;
        }
        if (!sectionState.canMoveUp(section) && !sectionState.canMoveDown(section)) {
            return;
        }
        sectionMoveMode = true;
        movingSection = section;
        sectionState.beginMove();
        expandCategoryPanel();
        focusCategory(section);
        showToast(R.string.section_move_hint);
    }

    private boolean onSectionKey(RutorSection section, int keyCode, KeyEvent event) {
        if (sectionMoveMode && movingSection != null) {
            boolean down = event.getAction() == KeyEvent.ACTION_DOWN;
            if (keyCode == KeyEvent.KEYCODE_DPAD_UP || keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
                if (down && event.getRepeatCount() == 0) {
                    moveSectionInRail(movingSection,
                            keyCode == KeyEvent.KEYCODE_DPAD_UP ? -1 : 1);
                }
                return true;
            }
            if (keyCode == KeyEvent.KEYCODE_ENTER
                    || keyCode == KeyEvent.KEYCODE_DPAD_CENTER) {
                if (!down) {
                    commitSectionMove();
                }
                return true;
            }
            return keyCode == KeyEvent.KEYCODE_DPAD_LEFT
                    || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT;
        }
        if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
            if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                if (section.isSearch()) {
                    focusSearchInput();
                } else if (section != RutorSection.SETTINGS) {
                    focusTorrentPosition(lastFocusedTorrentPosition);
                }
            }
            // Settings has its own right-hand focus target inside the settings panel.
            return section != RutorSection.SETTINGS;
        }
        return false;
    }

    private void moveSectionInRail(RutorSection section, int direction) {
        if (sectionState == null || categoryAdapter == null) {
            return;
        }
        int before = visibleSections.indexOf(section);
        if (!sectionState.move(section, direction)) {
            return;
        }
        int after = sectionState.visibleSections().indexOf(section);
        if (before < 0 || after < 0 || before == after) {
            return;
        }
        categoryAdapter.moveSection(section, after);
        binding.categoryList.post(() -> {
            if (binding != null && sectionMoveMode
                    && binding.categoryList.findFocus() == null) {
                focusCategory(section);
            }
        });
    }

    private void commitSectionMove() {
        if (!sectionMoveMode || sectionState == null) {
            return;
        }
        sectionState.commitMove();
        sectionMoveMode = false;
        movingSection = null;
        pendingMoveSection = null;
        pendingHideSection = null;
        categoryAdapter.select(currentSection);
    }

    private void cancelSectionMove() {
        if (!sectionMoveMode || sectionState == null) {
            return;
        }
        RutorSection focused = movingSection;
        List<RutorSection> restored = sectionState.cancelMove();
        sectionMoveMode = false;
        movingSection = null;
        pendingMoveSection = null;
        pendingHideSection = null;
        categoryFocusEnabled = false;
        categoryAdapter.setFocusSelectionEnabled(false);
        categoryAdapter.replaceSections(restored, currentSection);
        if (focused != null) {
            focusCategory(focused, () -> {
                categoryFocusEnabled = true;
                categoryAdapter.setFocusSelectionEnabled(true);
            });
        } else {
            categoryFocusEnabled = true;
            categoryAdapter.setFocusSelectionEnabled(true);
        }
    }

    private void hideSection(RutorSection section) {
        if (sectionState == null || !sectionState.canHide(section)) {
            return;
        }
        List<RutorSection> before = new ArrayList<>(visibleSections);
        int index = before.indexOf(section);
        if (!sectionState.hide(section)) {
            return;
        }
        List<RutorSection> after = sectionState.visibleSections();
        RutorSection focusTarget = section;
        if (index >= 0 && !after.isEmpty()) {
            focusTarget = after.get(Math.min(index, after.size() - 1));
            if (focusTarget == RutorSection.SETTINGS && after.size() > 1) {
                focusTarget = after.get(after.size() - 2);
            }
        }
        boolean wasCurrent = section == currentSection;
        categoryFocusEnabled = false;
        categoryAdapter.setFocusSelectionEnabled(false);
        categoryAdapter.replaceSections(after, wasCurrent ? focusTarget : currentSection);
        updateCategoryPanelWidth();
        if (wasCurrent) {
            loadSection(focusTarget, false);
        }
        focusCategory(focusTarget, () -> {
            categoryFocusEnabled = true;
            categoryAdapter.setFocusSelectionEnabled(true);
        });
    }

    private void restoreHiddenSections() {
        if (sectionState == null || !sectionState.restoreHidden()) {
            return;
        }
        categoryAdapter.replaceSections(sectionState.visibleSections(), currentSection);
        updateCategoryPanelWidth();
        showToast(R.string.sections_restored);
    }

    private void onGlobalFocusChanged(View oldFocus, View newFocus) {
        if (binding == null || newFocus == null) {
            return;
        }
        if (isDescendant(binding.contentPanel, newFocus)) {
            rememberTorrentFocus(newFocus);
            collapseCategoryPanel();
        } else if (isDescendant(binding.categoryPanel, newFocus)) {
            boolean wasCollapsed = categoryPanelCollapsed;
            expandCategoryPanel();
            if (wasCollapsed) {
                reloadCurrentSectionOnEnter = true;
            }
        }
    }

    /** Remembers which list row had focus so re-entering from the rail restores it. */
    private void rememberTorrentFocus(View focus) {
        if (binding == null) {
            return;
        }
        View child = focus;
        while (child != null && child.getParent() != binding.torrentList) {
            child = child.getParent() instanceof View ? (View) child.getParent() : null;
        }
        if (child == null) {
            return;
        }
        int position = binding.torrentList.getChildAdapterPosition(child);
        if (position != RecyclerView.NO_POSITION) {
            lastFocusedTorrentPosition = position;
        }
    }

    /**
     * Fits the rail to the widest visible label for the current font and scale.
     * The item text views fill the rail, so their wrap-content measurement cannot
     * shrink the rail after a narrower font is selected.
     */
    private void updateCategoryPanelWidth() {
        if (binding == null || !isAdded() || visibleSections.isEmpty()) {
            return;
        }
        LayoutInflater inflater = LayoutInflater.from(requireContext());
        int maxItemWidth = 0;
        for (RutorSection section : visibleSections) {
            ItemCategoryBinding probe = ItemCategoryBinding.inflate(
                    inflater, binding.categoryPanel, false);
            probe.categoryName.setText(section.getLabelRes());
            probe.categoryName.setCompoundDrawablesRelativeWithIntrinsicBounds(
                    CategoryAdapter.iconFor(section), 0, 0, 0);
            UiApplier.INSTANCE.bind(probe.getRoot());
            probe.getRoot().measure(
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
            maxItemWidth = Math.max(maxItemWidth, probe.getRoot().getMeasuredWidth());
        }
        int screenWidth = getResources().getDisplayMetrics().widthPixels;
        int maxPanelWidth = Math.max(1, Math.round(screenWidth * 0.45f));
        int panelWidth = Math.min(maxPanelWidth,
                maxItemWidth + binding.categoryPanel.getPaddingEnd());
        ViewGroup.LayoutParams params = binding.categoryPanel.getLayoutParams();
        if (params != null && params.width != panelWidth) {
            params.width = panelWidth;
            binding.categoryPanel.setLayoutParams(params);
            if (categoryPanelCollapsed) {
                categoryPanelExpandedWidth = panelWidth;
            }
        }
    }

    private static boolean isDescendant(ViewGroup parent, View child) {
        View current = child;
        while (current != null) {
            if (current == parent) {
                return true;
            }
            current = current.getParent() instanceof View ? (View) current.getParent() : null;
        }
        return false;
    }

    private void collapseCategoryPanel() {
        if (categoryPanelCollapsed || binding == null) {
            return;
        }
        categoryPanelCollapsed = true;
        View panel = binding.categoryPanel;
        categoryPanelExpandedWidth = panel.getWidth();
        panel.animate().cancel();
        panel.animate()
                .alpha(0f)
                .translationX(-categoryPanelExpandedWidth)
                .setDuration(160)
                .withEndAction(() -> {
                    if (binding == null || !categoryPanelCollapsed) {
                        return;
                    }
                    panel.setVisibility(View.GONE);
                    panel.setAlpha(1f);
                    panel.setTranslationX(0f);
                });
    }

    private void expandCategoryPanel() {
        if (!categoryPanelCollapsed || binding == null) {
            return;
        }
        categoryPanelCollapsed = false;
        View panel = binding.categoryPanel;
        panel.animate().cancel();
        panel.setVisibility(View.VISIBLE);
        updateCategoryPanelWidth();
        panel.setAlpha(0f);
        panel.setTranslationX(-Math.max(1, categoryPanelExpandedWidth));
        panel.animate()
                .alpha(1f)
                .translationX(0f)
                .setDuration(160)
                .withEndAction(() -> {
                    if (binding != null) {
                        panel.setAlpha(1f);
                        panel.setTranslationX(0f);
                    }
                });
    }

    void loadSection(RutorSection section, boolean focusFirstTorrent) {
        if (!viewReady || binding == null || torrentAdapter == null) {
            return;
        }
        if (settingsVisible) {
            hideSettingsPanel(false);
        }
        currentSection = section;
        if (sectionState != null) {
            sectionState.setLastSection(section);
        }
        nextPage = 1;
        loadingMore = false;
        noMorePages = false;
        lastFocusedTorrentPosition = 0;
        pendingContentFocus = false;
        contentReadyForSection = false;
        // A section switch must never inherit the previous section's pending spinner: an
        // empty search returns before starting its own load and used to spin forever.
        contentLoadPending = false;
        showContentLoading(false);
        final int generation = ++loadGeneration;
        categoryAdapter.select(section);
        torrentAdapter.submitList(new ArrayList<>());
        showEmptyState(0);
        showLoadingMore(false);
        binding.searchPanel.setVisibility(section.isSearch() ? View.VISIBLE : View.GONE);
        if (!section.isSearch()) {
            hideKeyboard();
        }

        if (section.isSearch() && currentQuery.trim().isEmpty()) {
            showEmptyState(R.string.search_empty);
            return;
        }
        if (section.isFavorites() || section.isHistory()) {
            loadLocalSection(section, generation, focusFirstTorrent);
            return;
        }

        final TorrentSort requestedSort = section.isSearch()
                ? searchSort : TorrentSort.NEWEST_DESC;
        final String requestedQuery = currentQuery;
        contentLoadPending = true;
        showContentLoading(true);
        try {
            executor.execute(() -> {
                List<TorrentItem> result;
                try {
                    result = fetchPage(section, requestedQuery, 0, requestedSort);
                } catch (Exception exception) {
                    postLoadError(generation, exception, false);
                    return;
                }
                postRemoteResult(generation, section, result, focusFirstTorrent);
            });
        } catch (RejectedExecutionException ignored) {
            // The fragment is already being destroyed.
        }
    }

    /**
     * Commits favorites/history from the in-memory snapshot when present and otherwise
     * reads the store off the UI thread. Decoding up to MAX_ITEMS JSON payloads on every
     * rail focus stalled the history tab by hundreds of milliseconds.
     */
    private void loadLocalSection(RutorSection section, int generation,
                                  boolean focusFirstTorrent) {
        final boolean favorites = section.isFavorites();
        final android.app.Activity activity = getActivity();
        if (activity == null) {
            return;
        }
        final List<TorrentItem> cached = favorites ? favoritesCache : historyCache;
        if (cached != null) {
            if (isCurrentLoad(generation)) {
                commitLocalList(section, cached, -1, focusFirstTorrent);
            }
            return;
        }
        contentLoadPending = true;
        showContentLoading(true);
        try {
            localExecutor.execute(() -> {
                List<TorrentItem> items;
                try {
                    items = favorites ? favoritesStore.items() : watchHistoryStore.items();
                    favoriteEnricher.enrich(items, favorites);
                } catch (RuntimeException exception) {
                    postLoadError(generation, exception, true);
                    return;
                }
                final List<TorrentItem> results = new ArrayList<>(items);
                // Only seed a still-empty cache: a newer snapshot may have landed meanwhile.
                if (favorites ? favoritesCache == null : historyCache == null) {
                    if (favorites) {
                        favoritesCache = results;
                    } else {
                        historyCache = results;
                    }
                }
                activity.runOnUiThread(() -> {
                    if (!isCurrentLoad(generation)) {
                        return;
                    }
                    commitLocalList(section, results, -1, focusFirstTorrent);
                });
            });
        } catch (RejectedExecutionException ignored) {
            // The fragment is already being destroyed.
        }
    }

    /** Drops decoded store snapshots so the next local focus re-reads the stores. */
    private void invalidateLocalCaches() {
        favoritesCache = null;
        historyCache = null;
    }

    private List<Integer> visibleCategoryIds() {
        List<Integer> ids = new ArrayList<>();
        if (sectionState == null) {
            return ids;
        }
        for (RutorSection section : sectionState.visibleSections()) {
            Integer id = section.getCategoryId();
            if (id != null && id > 0) {
                ids.add(id);
            }
        }
        return ids;
    }

    private List<TorrentItem> fetchPage(RutorSection section, String query, int page,
                                        TorrentSort sort) throws IOException {
        if (section.isTop()) {
            if (page > 0) {
                return new ArrayList<TorrentItem>();
            }
            return TopFeed.flatten(parser.getTopSections(), sectionState.visibleSections());
        }
        if (section.isSearch()) {
            return parser.searchTorrents(query, page, sort, visibleCategoryIds());
        }
        if (section.getCategoryId() != null) {
            return parser.getCategoryList(page, section.getCategoryId(), sort);
        }
        List<Integer> categories = visibleCategoryIds();
        return categories.isEmpty() ? new ArrayList<TorrentItem>()
                : parser.getCategoryList(page, categories.get(0), sort);
    }

    private boolean loadMore() {
        if (!viewReady || binding == null || torrentAdapter == null || settingsVisible) {
            return false;
        }
        if (currentSection.isTop() || currentSection.isFavorites()
                || currentSection.isHistory()) {
            return false;
        }
        if (currentSection.isSearch() && currentQuery.trim().isEmpty()) {
            return false;
        }
        if (loadingMore) {
            return true;
        }
        if (noMorePages || torrentAdapter.getItemCount() == 0) {
            return false;
        }

        final int generation = loadGeneration;
        final int page = nextPage;
        final RutorSection section = currentSection;
        final String query = currentQuery;
        final TorrentSort sort = section.isSearch() ? searchSort : TorrentSort.NEWEST_DESC;
        loadingMore = true;
        showLoadingMore(true);
        try {
            executor.execute(() -> {
                List<TorrentItem> result;
                try {
                    result = fetchPage(section, query, page, sort);
                } catch (Exception exception) {
                    postLoadMoreError(generation, exception);
                    return;
                }
                postLoadMoreResult(generation, section, result, page);
            });
        } catch (RejectedExecutionException ignored) {
            loadingMore = false;
            showLoadingMore(false);
            return false;
        }
        return true;
    }

    private void postLoadMoreResult(int generation, RutorSection section,
                                    List<TorrentItem> loaded, int page) {
        android.app.Activity activity = getActivity();
        if (activity == null) {
            return;
        }
        List<TorrentItem> results = loaded == null
                ? new ArrayList<>() : new ArrayList<>(loaded);
        if (torrentStoreRepository.updateIfPresentInAllCollections(results) > 0) {
            invalidateLocalCaches();
            homeChannelsManager.syncAsync();
        }
        activity.runOnUiThread(() -> {
            if (!isCurrentLoad(generation) || section != currentSection) {
                return;
            }
            loadingMore = false;
            showLoadingMore(false);
            if (results.isEmpty()) {
                noMorePages = true;
                return;
            }
            List<TorrentItem> current = new ArrayList<>(torrentAdapter.getCurrentList());
            Set<Long> known = new LinkedHashSet<>();
            for (TorrentItem item : current) {
                known.add(item.getTorrentId());
            }
            boolean changed = false;
            for (TorrentItem item : results) {
                if (known.add(item.getTorrentId())) {
                    current.add(item);
                    changed = true;
                }
            }
            nextPage = page + 1;
            if (changed) {
                favoriteEnricher.enrich(current, false);
                torrentAdapter.submitList(current);
            }
        });
    }

    private void postLoadMoreError(int generation, Exception exception) {
        android.app.Activity activity = getActivity();
        if (activity == null) {
            return;
        }
        activity.runOnUiThread(() -> {
            if (!isCurrentLoad(generation)) {
                return;
            }
            loadingMore = false;
            showLoadingMore(false);
            showToast(userMessage(requireContext(), exception));
        });
    }

    private void showLoadingMore(boolean show) {
        if (binding == null) {
            return;
        }
        binding.pageContainer.removeAllViews();
        if (!show) {
            binding.pageContainer.setVisibility(View.GONE);
            return;
        }
        binding.pageContainer.setVisibility(View.VISIBLE);
        ProgressBar progress = new ProgressBar(requireContext(), null,
                android.R.attr.progressBarStyleSmall);
        int size = Math.round(18 * getResources().getDisplayMetrics().density);
        progress.setLayoutParams(new LinearLayout.LayoutParams(size, size));
        binding.pageContainer.addView(progress);
    }

    private void postRemoteResult(int generation, RutorSection section,
                                  List<TorrentItem> loaded, boolean focusFirstTorrent) {
        android.app.Activity activity = getActivity();
        if (activity == null) {
            return;
        }
        List<TorrentItem> results = loaded == null
                ? new ArrayList<>() : new ArrayList<>(loaded);
        favoriteEnricher.enrich(results, false);
        int refreshed = torrentStoreRepository.updateIfPresentInAllCollections(results);
        if (refreshed > 0) {
            invalidateLocalCaches();
            homeChannelsManager.syncAsync();
        }
        activity.runOnUiThread(() -> {
            if (!isCurrentLoad(generation)) {
                return;
            }
            contentLoadPending = false;
            showContentLoading(false);
            torrentAdapter.submitList(results, () -> {
                if (!isCurrentLoad(generation)) {
                    return;
                }
                contentReadyForSection = true;
                binding.torrentList.scrollToPosition(0);
                if (focusFirstTorrent && !results.isEmpty()) {
                    focusTorrentPosition(0);
                } else if (pendingContentFocus) {
                    pendingContentFocus = false;
                    if (!results.isEmpty()) {
                        focusTorrentPosition(lastFocusedTorrentPosition);
                    }
                }
            });
            hideNetworkProblemBanner();
            showEmptyState(results.isEmpty()
                    ? (section.isSearch() ? R.string.search_empty_results : R.string.no_torrents)
                    : 0);
        });
    }

    private void postLoadError(int generation, Exception exception,
                               boolean localStoreError) {
        android.util.Log.e("RutorushkaLoad", "Catalog load failed", exception);
        android.app.Activity activity = getActivity();
        if (activity == null) {
            return;
        }
        activity.runOnUiThread(() -> {
            if (!isCurrentLoad(generation)) {
                return;
            }
            pendingContentFocus = false;
            contentReadyForSection = true;
            contentLoadPending = false;
            showContentLoading(false);
            if (localStoreError) {
                // Reading favorites/history failed; this is not a network problem.
                showEmptyState(R.string.local_store_error);
                showToast(R.string.local_store_error);
            } else {
                showEmptyState(R.string.sources_unavailable);
                showNetworkProblemBanner(R.string.runtime_connection_lost,
                        ProblemBanner.RUNTIME, false);
                showToast(userMessage(requireContext(), exception));
            }
        });
    }

    private static int indexOfLanguage(String[] tags, LocaleListCompat locales) {
        if (locales.isEmpty()) {
            return 0;
        }
        String language = locales.get(0).getLanguage();
        for (int index = 0; index < tags.length; index++) {
            if (tags[index].equals(language)) {
                return index;
            }
        }
        return 0;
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
        return viewReady && binding != null && generation == loadGeneration && isAdded();
    }

    private void commitLocalList(RutorSection section, List<TorrentItem> items,
                                 int preferredPosition, boolean focusFirst) {
        contentLoadPending = false;
        showContentLoading(false);
        List<TorrentItem> results = items == null ? new ArrayList<>() : new ArrayList<>(items);
        contentReadyForSection = true;
        pendingContentFocus = false;
        showLoadingMore(false);
        torrentAdapter.submitList(results, () -> {
            if (!viewReady || binding == null) {
                return;
            }
            binding.torrentList.scrollToPosition(0);
            if (!results.isEmpty()) {
                int position = focusFirst ? 0
                        : Math.max(0, Math.min(preferredPosition, results.size() - 1));
                if (focusFirst || preferredPosition >= 0) {
                    focusTorrentPosition(position);
                }
            }
        });
        showEmptyState(results.isEmpty()
                ? (section.isFavorites()
                        ? R.string.favorites_empty : R.string.watch_history_empty)
                : 0);
    }

    /** Keeps a broken local database from crashing UI actions on the favorites/history tabs. */
    private void handleLocalStoreFailure(RuntimeException exception) {
        android.util.Log.e("RutorushkaStore", "Local store operation failed", exception);
        if (currentSection != null
                && (currentSection.isFavorites() || currentSection.isHistory())) {
            showEmptyState(R.string.local_store_error);
        }
        showToast(R.string.local_store_error);
    }

    void toggleFavorite(TorrentItem item) {
        if (favoritesStore == null || torrentAdapter == null) {
            return;
        }
        int position = findPosition(item);
        final boolean added;
        try {
            added = favoritesStore.toggle(item);
        } catch (RuntimeException exception) {
            handleLocalStoreFailure(exception);
            return;
        }
        favoritesCache = null;
        if (currentSection.isFavorites()) {
            final List<TorrentItem> favorites;
            try {
                favorites = favoritesStore.items();
            } catch (RuntimeException exception) {
                handleLocalStoreFailure(exception);
                return;
            }
            favoritesCache = new ArrayList<>(favorites);
            commitLocalList(RutorSection.FAVORITES, favorites, position, false);
            if (favorites.isEmpty()) {
                binding.categoryList.post(() -> focusCategory(RutorSection.FAVORITES));
            }
        } else if (position >= 0) {
            torrentAdapter.notifyItemChanged(position);
        }
        showToast(added ? R.string.favorite_added : R.string.favorite_removed);
        homeChannelsManager.syncAsync();
    }

    void removeHistoryItem(TorrentItem item) {
        if (watchHistoryStore == null || torrentAdapter == null) {
            return;
        }
        int position = findPosition(item);
        final boolean removed;
        try {
            removed = watchHistoryStore.remove(item.getTorrentId());
        } catch (RuntimeException exception) {
            handleLocalStoreFailure(exception);
            return;
        }
        if (!removed) {
            return;
        }
        final List<TorrentItem> remaining;
        try {
            remaining = watchHistoryStore.items();
        } catch (RuntimeException exception) {
            handleLocalStoreFailure(exception);
            return;
        }
        historyCache = new ArrayList<>(remaining);
        commitLocalList(RutorSection.HISTORY, remaining, position, false);
        if (remaining.isEmpty()) {
            binding.categoryList.post(() -> focusCategory(RutorSection.HISTORY));
        }
        showToast(R.string.watch_history_removed);
        homeChannelsManager.syncAsync();
    }

    private int findPosition(TorrentItem item) {
        List<TorrentItem> current = torrentAdapter.getCurrentList();
        for (int position = 0; position < current.size(); position++) {
            if (current.get(position).getTorrentId() == item.getTorrentId()) {
                return position;
            }
        }
        return -1;
    }

    private void onRightAction(TorrentItem item) {
        if (currentSection.isHistory()) {
            removeHistoryItem(item);
        } else {
            toggleFavorite(item);
        }
    }

    private void openItem(TorrentItem item) {
        if (item == null || item.getTorrentId() <= 0) {
            return;
        }
        recentlyOpenedStore.add(item);
        homeChannelsManager.syncOpenedItem(item);
        startActivity(DetailsActivity.createIntent(requireContext(), item, false));
    }

    void focusTorrentPosition(int position) {
        if (!viewReady || binding == null || torrentAdapter == null) {
            return;
        }
        if (!contentReadyForSection) {
            if (currentSection.isTop() || currentSection.getCategoryId() != null
                    || (currentSection.isSearch() && !currentQuery.trim().isEmpty())) {
                pendingContentFocus = true;
            }
            return;
        }
        if (torrentAdapter.getItemCount() == 0) {
            pendingContentFocus = false;
            return;
        }
        pendingContentFocus = false;
        int safePosition = Math.max(0, Math.min(position, torrentAdapter.getItemCount() - 1));
        lastFocusedTorrentPosition = safePosition;
        binding.torrentList.scrollToPosition(safePosition);
        binding.torrentList.post(() -> requestTorrentFocus(safePosition, 0));
    }

    private void requestTorrentFocus(int position, int attempt) {
        if (!viewReady || binding == null || attempt > 2) {
            return;
        }
        RecyclerView.ViewHolder holder = binding.torrentList.findViewHolderForAdapterPosition(position);
        if (holder != null) {
            holder.itemView.requestFocus();
        } else {
            binding.torrentList.post(() -> requestTorrentFocus(position, attempt + 1));
        }
    }

    void focusCategory(int position) {
        focusCategory(position, null);
    }

    private void focusCategory(int position, @Nullable Runnable onFocused) {
        if (!viewReady || binding == null || categoryAdapter == null || position < 0) {
            if (onFocused != null) {
                onFocused.run();
            }
            return;
        }
        binding.categoryList.scrollToPosition(position);
        binding.categoryList.post(() -> requestCategoryFocus(position, 0, onFocused));
    }

    private void focusCategory(RutorSection section) {
        focusCategory(visibleSections.indexOf(section));
    }

    private void focusCategory(RutorSection section, @Nullable Runnable onFocused) {
        focusCategory(visibleSections.indexOf(section), onFocused);
    }

    private void requestCategoryFocus(int position, int attempt, @Nullable Runnable onFocused) {
        if (!viewReady || binding == null || attempt > 2) {
            if (onFocused != null) {
                onFocused.run();
            }
            return;
        }
        RecyclerView.ViewHolder holder = binding.categoryList.findViewHolderForAdapterPosition(position);
        if (holder != null) {
            holder.itemView.requestFocus();
            if (onFocused != null) {
                onFocused.run();
            }
        } else {
            binding.categoryList.post(() ->
                    requestCategoryFocus(position, attempt + 1, onFocused));
        }
    }

    private void submitSearch() {
        if (binding == null || !isAdded()) {
            return;
        }
        String query = binding.searchInput.getEditor().getText().toString().trim();
        if (query.isEmpty()) {
            showToast(R.string.search_empty);
            return;
        }
        currentQuery = query;
        searchHistoryStore.add(query);
        refreshSearchHistorySuggestions();
        binding.searchInput.dismissSuggestions();
        hideKeyboard();
        loadSection(RutorSection.SEARCH, false);
    }

    private void launchVoiceSearch() {
        if (!isAdded() || !isResumed()) {
            return;
        }
        // The external recognizer activity owns its own microphone permission. Only request
        // RECORD_AUDIO for the in-process SpeechRecognizer path.
        if (!SpeechRecognizer.isRecognitionAvailable(requireContext())) {
            launchRecognizerIntent();
            return;
        }
        if (ContextCompat.checkSelfPermission(requireContext(),
                Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            microphonePermissionLauncher.launch(Manifest.permission.RECORD_AUDIO);
            return;
        }
        startSpeechRecognition();
    }

    private void startSpeechRecognition() {
        destroySpeechRecognizer();
        SpeechRecognizer recognizer = SpeechRecognizer.createSpeechRecognizer(requireContext());
        speechRecognizer = recognizer;
        recognizer.setRecognitionListener(new RecognitionListener() {
            private boolean isCurrent() {
                return speechRecognizer == recognizer;
            }

            @Override
            public void onReadyForSpeech(Bundle parameters) {
            }

            @Override
            public void onBeginningOfSpeech() {
            }

            @Override
            public void onRmsChanged(float rmsdB) {
            }

            @Override
            public void onBufferReceived(byte[] buffer) {
            }

            @Override
            public void onEndOfSpeech() {
            }

            @Override
            public void onError(int error) {
                if (!isCurrent()) {
                    return;
                }
                destroySpeechRecognizer();
                showToast(R.string.voice_search_no_result);
            }

            @Override
            public void onResults(Bundle results) {
                if (!isCurrent()) {
                    return;
                }
                ArrayList<String> matches = results.getStringArrayList(
                        SpeechRecognizer.RESULTS_RECOGNITION);
                destroySpeechRecognizer();
                if (matches == null || matches.isEmpty() || matches.get(0).trim().isEmpty()) {
                    showToast(R.string.voice_search_no_result);
                    return;
                }
                if (binding != null) {
                    binding.searchInput.getEditor().setText(matches.get(0));
                    binding.searchInput.getEditor().setSelection(matches.get(0).length());
                }
                submitSearch();
            }

            @Override
            public void onPartialResults(Bundle partialResults) {
                if (!isCurrent()) {
                    return;
                }
                ArrayList<String> matches = partialResults.getStringArrayList(
                        SpeechRecognizer.RESULTS_RECOGNITION);
                if (matches != null && !matches.isEmpty() && binding != null) {
                    binding.searchInput.getEditor().setText(matches.get(0));
                    binding.searchInput.getEditor().setSelection(matches.get(0).length());
                }
            }

            @Override
            public void onEvent(int eventType, Bundle params) {
            }
        });
        Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
        intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
        intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, interfaceLocale().toLanguageTag());
        intent.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
        try {
            recognizer.startListening(intent);
        } catch (IllegalStateException | SecurityException exception) {
            // Recognition service may be unavailable, start-restricted from background, or
            // refuse bindService (e.g. Yandex on UGOOS X4Q). Fall back to the external
            // recognizer activity, which owns its own permission and service binding.
            destroySpeechRecognizer();
            launchRecognizerIntent();
        }
    }

    private void launchRecognizerIntent() {
        Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
        intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
        intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, interfaceLocale().toLanguageTag());
        intent.putExtra(RecognizerIntent.EXTRA_PROMPT, getString(R.string.voice_search_prompt));
        intent.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1);
        try {
            voiceSearchLauncher.launch(intent);
        } catch (ActivityNotFoundException | IllegalStateException | SecurityException exception) {
            showToast(R.string.voice_search_unavailable);
        }
    }

    private void destroySpeechRecognizer() {
        if (speechRecognizer != null) {
            speechRecognizer.destroy();
            speechRecognizer = null;
        }
    }


    private void handleVoiceSearchResult(androidx.activity.result.ActivityResult result) {
        if (result.getResultCode() != Activity.RESULT_OK || result.getData() == null) {
            showToast(R.string.voice_search_no_result);
            return;
        }
        ArrayList<String> matches = result.getData().getStringArrayListExtra(
                RecognizerIntent.EXTRA_RESULTS);
        if (matches == null || matches.isEmpty() || matches.get(0).trim().isEmpty()) {
            showToast(R.string.voice_search_no_result);
            return;
        }
        if (binding != null) {
            binding.searchInput.getEditor().setText(matches.get(0));
            binding.searchInput.getEditor().setSelection(matches.get(0).length());
        }
        submitSearch();
    }

    private void focusSearchInput() {
        if (binding == null) {
            return;
        }
        binding.searchInput.post(() -> {
            if (binding != null) {
                binding.searchInput.requestFocus();
            }
        });
    }

    private Locale interfaceLocale() {
        Context context = getContext();
        if (context == null) {
            return Locale.getDefault();
        }
        Configuration configuration = context.getResources().getConfiguration();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            return configuration.getLocales().get(0);
        }
        return configuration.locale;
    }

    private boolean hideKeyboard() {
        return binding != null && binding.searchInput.hideKeyboard();
    }

    private void showSettingsPanel(boolean focusContent) {
        if (!viewReady || binding == null) {
            return;
        }
        if (settingsVisible) {
            if (focusContent && settingsBinding != null) {
                focusSettingsPanel(settingsBinding);
            }
            return;
        }
        if (settingsBinding == null) {
            buildSettingsPanel();
        }
        refreshSettingsPanel();
        NetworkSettingsUi.showProblem(settingsBinding, 0);

        settingsVisible = true;
        torrentVisibilityBeforeSettings = binding.torrentList.getVisibility();
        emptyVisibilityBeforeSettings = binding.emptyState.getVisibility();
        pageVisibilityBeforeSettings = binding.pageContainer.getVisibility();
        searchVisibilityBeforeSettings = binding.searchPanel.getVisibility();
        pendingEmptyStateMessage = -1;
        categoryAdapter.select(RutorSection.SETTINGS);
        binding.categoryList.setNextFocusRightId(R.id.settings_font_value);
        binding.searchPanel.setVisibility(View.GONE);
        binding.torrentList.setVisibility(View.GONE);
        binding.emptyState.setVisibility(View.GONE);
        binding.pageContainer.setVisibility(View.GONE);
        binding.contentLoading.setVisibility(View.GONE);
        stopContentLoadingAnimation();
        binding.settingsPanel.setVisibility(View.VISIBLE);
        if (focusContent) {
            binding.settingsPanel.post(() -> focusSettingsPanel(settingsBinding));
        }
    }

    /**
     * Inflates and wires the settings panel once per fragment view. Rebuilding the whole
     * hierarchy on every rail focus of the Настройки item blocked the UI thread for
     * hundreds of milliseconds during fast section navigation.
     */
    private void buildSettingsPanel() {
        binding.settingsPanel.removeAllViews();
        final DialogSettingsBinding dialogBinding = DialogSettingsBinding.inflate(
                getLayoutInflater(), binding.settingsPanel, true);
        settingsBinding = dialogBinding;
        UiApplier.INSTANCE.bind(binding.settingsPanel);
        configureSettingsFocus(dialogBinding);
        installUpdateBlockOverlay();

        final SeekBar scaleSeekBar = dialogBinding.settingsUiScale;
        final TextView scaleValue = dialogBinding.settingsUiScaleValue;
        scaleSeekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                int percent = progress + UiScale.MIN_PERCENT;
                scaleValue.setText(percent + "%");
                selectScale(UiScale.fromPercent(percent));
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
            }
        });

        final AppearanceState.FontType[] fontTypes = {
                AppearanceState.FontType.SYSTEM,
                AppearanceState.FontType.PLAY,
                AppearanceState.FontType.PT_SANS_NARROW
        };
        final List<Object> fontLabels = Arrays.<Object>asList(
                getString(R.string.font_system), getString(R.string.font_play),
                getString(R.string.font_pt_sans_narrow));
        final ChoiceFieldView fontValue = dialogBinding.settingsFontValue;
        renderSettingsFont = () -> fontValue.setChoice(R.string.font_type_title,
                fontLabels.get(Arrays.asList(fontTypes).indexOf(
                        AppearanceState.INSTANCE.getFontType())));
        fontValue.setOnClickListener(v -> NetworkSettingsUi.showChoice(this,
                R.string.font_type_title, fontLabels,
                Arrays.asList(fontTypes).indexOf(AppearanceState.INSTANCE.getFontType()),
                which -> {
                    AppearanceState.INSTANCE.setFont(fontTypes[which]);
                    renderSettingsFont.run();
                }));

        final AppearanceState.ColorScheme[] colorSchemes =
                AppearanceState.ColorScheme.values();
        final List<Object> colorSchemeLabels = new ArrayList<>();
        for (AppearanceState.ColorScheme scheme : colorSchemes) {
            colorSchemeLabels.add(getString(scheme.getLabelRes()));
        }
        final ChoiceFieldView colorSchemeValue = dialogBinding.settingsColorSchemeValue;
        renderSettingsColorScheme = () -> colorSchemeValue.setChoice(
                R.string.color_scheme_title,
                getString(AppearanceState.INSTANCE.getColorScheme().getLabelRes()));
        colorSchemeValue.setOnClickListener(v -> NetworkSettingsUi.showChoice(this,
                R.string.color_scheme_title, colorSchemeLabels,
                Arrays.asList(colorSchemes).indexOf(AppearanceState.INSTANCE.getColorScheme()),
                which -> {
                    if (colorSchemes[which] == AppearanceState.INSTANCE.getColorScheme()) {
                        return;
                    }
                    AppearanceState.INSTANCE.setColorScheme(colorSchemes[which]);
                    requireActivity().recreate();
                }));

        dialogBinding.settingsRememberSection.setOnCheckedChangeListener(
                (button, checked) -> sectionState.setRememberLastSection(checked));

        dialogBinding.settingsHomeRecommendations.setOnCheckedChangeListener((button, checked) -> {
            HomeChannelsSettings.setEnabled(requireContext(), checked);
            homeChannelsManager.syncAsync();
        });

        dialogBinding.settingsPreferTorrserve.setOnCheckedChangeListener((button, checked) ->
                PlaybackSettings.setPreferTorrServe(requireContext(), checked));

        NetworkSettingsUi.bind(this, dialogBinding, this::onNetworkSettingsApplied);
        WebRemoteSettingsUi.bind(this, dialogBinding,
                () -> updateSettingsFocusTargets(dialogBinding));

        // Language picker: appcompat persists the choice (autoStoreLocales in the manifest)
        // and recreates the activity; the settings panel is restored from saved state.
        final Context dialogContext = requireContext();
        final LocaleListCompat systemLocales = LocaleListCompat.getEmptyLocaleList();
        final String[] languageTags = {"", "ru", "be", "uk", "kk", "ka", "hy", "az"};
        final List<Object> languageLabels = Arrays.<Object>asList(
                dialogContext.getString(R.string.language_system),
                "Русский", "Беларуская", "Українська", "Қазақша",
                "ქართული", "Հայերեն", "Azərbaycanca");
        final ChoiceFieldView languageValue = dialogBinding.settingsLanguageValue;
        renderSettingsLanguage = () -> {
            LocaleListCompat current = AppCompatDelegate.getApplicationLocales();
            String tag = current.isEmpty() ? "" : current.get(0).getLanguage();
            for (int index = 0; index < languageTags.length; index++) {
                if (languageTags[index].equals(tag)) {
                    languageValue.setChoice(R.string.language_title, languageLabels.get(index));
                    return;
                }
            }
            languageValue.setChoice(R.string.language_title, languageLabels.get(0));
        };
        languageValue.setOnClickListener(v -> NetworkSettingsUi.showChoice(this,
                R.string.language_title, languageLabels,
                Math.max(0, indexOfLanguage(languageTags,
                        AppCompatDelegate.getApplicationLocales())),
                which -> AppCompatDelegate.setApplicationLocales(
                        languageTags[which].isEmpty()
                                ? systemLocales
                                : LocaleListCompat.forLanguageTags(languageTags[which]))));

        updateSettingsHistoryButton = () -> {
            boolean hasHistory = false;
            try {
                hasHistory = watchHistoryStore != null && watchHistoryStore.hasAny();
            } catch (RuntimeException exception) {
                handleLocalStoreFailure(exception);
            }
            dialogBinding.settingsHistoryClear.setEnabled(hasHistory);
            dialogBinding.settingsHistoryClear.setAlpha(hasHistory ? 1.0f : 0.45f);
            updateSettingsFocusTargets(dialogBinding);
        };
        dialogBinding.settingsHistoryClear.setOnClickListener(
                v -> confirmClearHistory(updateSettingsHistoryButton));

        updateSettingsRestoreSectionsButton = () -> {
            boolean hasHidden = sectionState != null && sectionState.hasHiddenSections();
            dialogBinding.settingsRestoreSections.setEnabled(hasHidden);
            dialogBinding.settingsRestoreSections.setAlpha(hasHidden ? 1.0f : 0.45f);
            updateSettingsFocusTargets(dialogBinding);
        };
        dialogBinding.settingsRestoreSections.setOnClickListener(v -> {
            restoreHiddenSections();
            updateSettingsRestoreSectionsButton.run();
            dialogBinding.settingsDbCheck.requestFocus();
        });
        dialogBinding.settingsDbCheck.setOnClickListener(v -> checkDatabase());

        dialogBinding.settingsUpdateCheck.setOnClickListener(v -> checkForUpdates());
        dialogBinding.settingsUpdateInstall.setOnClickListener(v -> startUpdate());
        dialogBinding.settingsUpdateReportSend.setOnClickListener(v -> sendUpdateReport());
        dialogBinding.settingsUpdateReportExport.setOnClickListener(v -> exportUpdateReport());

        dialogBinding.settingsVersion.setText(
                getString(R.string.settings_version, BuildConfig.VERSION_NAME));
        dialogBinding.settingsClose.setOnClickListener(v -> hideSettingsPanel(true));
    }

    /** Re-reads current values into the cached settings panel on every show. */
    private void refreshSettingsPanel() {
        DialogSettingsBinding dialogBinding = settingsBinding;
        if (dialogBinding == null) {
            return;
        }

        final SeekBar scaleSeekBar = dialogBinding.settingsUiScale;
        final TextView scaleValue = dialogBinding.settingsUiScaleValue;
        scaleSeekBar.setProgress(AppearanceState.INSTANCE.getScalePercent() - UiScale.MIN_PERCENT);
        scaleValue.setText(AppearanceState.INSTANCE.getScalePercent() + "%");

        renderSettingsFont.run();
        renderSettingsColorScheme.run();

        dialogBinding.settingsRememberSection.setOnCheckedChangeListener(null);
        dialogBinding.settingsRememberSection.setChecked(sectionState.remembersLastSection());
        dialogBinding.settingsRememberSection.setOnCheckedChangeListener(
                (button, checked) -> sectionState.setRememberLastSection(checked));

        dialogBinding.settingsHomeRecommendations.setOnCheckedChangeListener(null);
        dialogBinding.settingsHomeRecommendations.setChecked(
                HomeChannelsSettings.isEnabled(requireContext()));
        dialogBinding.settingsHomeRecommendations.setOnCheckedChangeListener((button, checked) -> {
            HomeChannelsSettings.setEnabled(requireContext(), checked);
            homeChannelsManager.syncAsync();
        });

        dialogBinding.settingsPreferTorrserve.setOnCheckedChangeListener(null);
        dialogBinding.settingsPreferTorrserve.setChecked(
                PlaybackSettings.preferTorrServe(requireContext()));
        dialogBinding.settingsPreferTorrserve.setOnCheckedChangeListener((button, checked) ->
                PlaybackSettings.setPreferTorrServe(requireContext(), checked));

        NetworkSettingsUi.bind(this, dialogBinding, this::onNetworkSettingsApplied);
        WebRemoteSettingsUi.bind(this, dialogBinding,
                () -> updateSettingsFocusTargets(dialogBinding));

        renderSettingsLanguage.run();
        updateSettingsHistoryButton.run();
        updateSettingsRestoreSectionsButton.run();
        renderUpdateState();
    }

    private void renderUpdateState() {
        DialogSettingsBinding dialogBinding = settingsBinding;
        if (dialogBinding == null) {
            return;
        }
        String status;
        boolean installVisible = false;
        int installText = R.string.update_action;
        switch (updateState) {
            case CHECKING:
                status = updateStatusDetail.isEmpty()
                        ? getString(R.string.update_status_checking) : updateStatusDetail;
                break;
            case UP_TO_DATE:
                status = getString(R.string.update_status_up_to_date, BuildConfig.VERSION_NAME);
                break;
            case AVAILABLE:
                status = getString(R.string.update_status_available,
                        availableUpdate == null ? "" : availableUpdate.getVersionName());
                installVisible = true;
                break;
            case DOWNLOADING:
                if (updateDownloadPercent >= 0) {
                    status = getString(R.string.update_status_downloading_percent,
                            updateDownloadPercent);
                } else if (!updateStatusDetail.isEmpty()) {
                    status = updateStatusDetail;
                } else {
                    status = getString(R.string.update_status_downloading);
                }
                installVisible = true;
                installText = R.string.update_downloading_button;
                break;
            case READY:
                status = getString(R.string.update_status_ready);
                installVisible = true;
                break;
            case ERROR:
                status = updateStatusDetail;
                installVisible = availableUpdate != null || downloadedUpdateFile != null;
                break;
            case IDLE:
            default:
                status = getString(R.string.update_status_idle, BuildConfig.VERSION_NAME);
                break;
        }
        dialogBinding.settingsUpdateStatus.setText(status);
        dialogBinding.settingsUpdateCheck.setEnabled(true);
        dialogBinding.settingsUpdateCheck.setAlpha(1.0f);
        dialogBinding.settingsUpdateInstall.setVisibility(
                installVisible ? View.VISIBLE : View.GONE);
        dialogBinding.settingsUpdateInstall.setEnabled(true);
        dialogBinding.settingsUpdateInstall.setAlpha(1.0f);
        dialogBinding.settingsUpdateInstall.setText(installText);
        dialogBinding.settingsUpdateCheck.setNextFocusRightId(installVisible
                ? R.id.settings_update_install : View.NO_ID);
        dialogBinding.settingsUpdateReportRow.setVisibility(
                updateState == UpdateState.ERROR && updateLog != null
                        ? View.VISIBLE : View.GONE);

        boolean blocking = updateState == UpdateState.CHECKING
                || updateState == UpdateState.DOWNLOADING;
        if (updateBlockOverlay != null) {
            if (blocking) {
                if (updateBlockMessage != null) {
                    updateBlockMessage.setText(status);
                }
                updateBlockOverlay.setContentDescription(status);
                if (updateBlockOverlay.getVisibility() != View.VISIBLE) {
                    updateBlockOverlay.setVisibility(View.VISIBLE);
                    updateBlockOverlay.requestFocus();
                } else if (!updateBlockOverlay.hasFocus()) {
                    updateBlockOverlay.requestFocus();
                }
            } else if (updateBlockOverlay.getVisibility() == View.VISIBLE) {
                updateBlockOverlay.setVisibility(View.GONE);
                if (settingsVisible) {
                    dialogBinding.settingsUpdateCheck.requestFocus();
                }
            }
        }
    }

    private void installUpdateBlockOverlay() {
        if (binding == null) {
            return;
        }
        float density = getResources().getDisplayMetrics().density;
        FrameLayout overlay = new FrameLayout(requireContext());
        overlay.setBackgroundColor(0xB3000000);
        overlay.setFocusable(true);
        overlay.setFocusableInTouchMode(true);
        overlay.setClickable(true);
        overlay.setOnKeyListener((view, keyCode, event) -> true);
        overlay.setOnTouchListener((view, event) -> true);

        LinearLayout content = new LinearLayout(requireContext());
        content.setOrientation(LinearLayout.VERTICAL);
        content.setGravity(Gravity.CENTER);
        int padding = Math.round(24 * density);
        content.setPadding(padding, padding, padding, padding);

        ProgressBar progress = new ProgressBar(requireContext());
        int progressSize = Math.round(48 * density);
        content.addView(progress, new LinearLayout.LayoutParams(progressSize, progressSize));

        TextView message = new TextView(requireContext());
        message.setTextColor(0xFFFFFFFF);
        message.setTextSize(16f);
        message.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams messageParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        messageParams.topMargin = Math.round(16 * density);
        content.addView(message, messageParams);

        overlay.addView(content, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER));
        overlay.setVisibility(View.GONE);
        binding.settingsPanel.addView(overlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        UiApplier.INSTANCE.bind(overlay);
        updateBlockOverlay = overlay;
        updateBlockMessage = message;
    }

    private void checkForUpdates() {
        if (updateState == UpdateState.CHECKING || updateState == UpdateState.DOWNLOADING) {
            return;
        }
        if (NetworkSettingsUi.isDiagnosing()) {
            UiToast.show(requireContext(),
                    getString(R.string.network_diagnostics_running), Toast.LENGTH_SHORT);
            return;
        }
        updateState = UpdateState.CHECKING;
        updateStatusDetail = "";
        final Context context = requireContext().getApplicationContext();
        final String currentVersion = BuildConfig.VERSION_NAME;
        final DiagnosticLog log = new DiagnosticLog(context,
                context.getString(R.string.update_diagnostics_log_title));
        updateLog = log;
        renderUpdateState();
        try {
            updateExecutor.execute(() -> {
                try {
                    GithubAccess access = new GithubAccess(context,
                            NetworkClient.getInstance(context), log::line);
                    UpdateChecker.UpdateInfo info = UpdateChecker.check(
                            currentVersion, access, log, this::postUpdatePhase);
                    postUpdateCheckResult(info);
                } catch (Exception exception) {
                    log.throwable("update check failed", exception);
                    postUpdateError(R.string.update_check_error, exception);
                }
            });
        } catch (RejectedExecutionException ignored) {
            // The fragment is already being destroyed.
        }
    }

    private void postUpdatePhase(UpdateChecker.Phase phase) {
        Activity activity = getActivity();
        if (activity == null) {
            return;
        }
        activity.runOnUiThread(() -> {
            if (updateState != UpdateState.CHECKING
                    && updateState != UpdateState.DOWNLOADING) {
                return;
            }
            updateStatusDetail = phase == UpdateChecker.Phase.LOCATING
                    ? getString(R.string.update_status_finding_access) : "";
            renderUpdateState();
        });
    }

    private void postUpdateCheckResult(@Nullable UpdateChecker.UpdateInfo info) {
        Activity activity = getActivity();
        if (activity == null) {
            return;
        }
        activity.runOnUiThread(() -> {
            if (info == null) {
                availableUpdate = null;
                downloadedUpdateFile = null;
                updateState = UpdateState.UP_TO_DATE;
            } else {
                if (availableUpdate == null
                        || !availableUpdate.getVersionName().equals(info.getVersionName())) {
                    downloadedUpdateFile = null;
                }
                availableUpdate = info;
                updateState = UpdateState.AVAILABLE;
            }
            renderUpdateState();
        });
    }

    private void startUpdate() {
        if (updateState == UpdateState.CHECKING || updateState == UpdateState.DOWNLOADING) {
            return;
        }
        if (NetworkSettingsUi.isDiagnosing()) {
            UiToast.show(requireContext(),
                    getString(R.string.network_diagnostics_running), Toast.LENGTH_SHORT);
            return;
        }
        if (downloadedUpdateFile != null && downloadedUpdateFile.isFile()
                && downloadedUpdateFile.length() > 0) {
            installUpdateFile(downloadedUpdateFile);
            return;
        }
        if (availableUpdate == null) {
            checkForUpdates();
            return;
        }
        updateState = UpdateState.DOWNLOADING;
        updateDownloadPercent = -1;
        updateStatusDetail = "";
        final Context context = requireContext().getApplicationContext();
        final UpdateChecker.UpdateInfo info = availableUpdate;
        final DiagnosticLog log = updateLog != null ? updateLog
                : new DiagnosticLog(context,
                context.getString(R.string.update_diagnostics_log_title));
        updateLog = log;
        renderUpdateState();
        try {
            updateExecutor.execute(() -> {
                try {
                    GithubAccess access = new GithubAccess(context,
                            NetworkClient.getInstance(context), log::line);
                    File file = UpdateChecker.download(
                            new File(context.getCacheDir(), "updates"), info, access,
                            log, this::postUpdatePhase, percent -> postUpdateProgress(percent));
                    postUpdateDownloaded(file);
                } catch (Exception exception) {
                    log.throwable("update download failed", exception);
                    postUpdateError(R.string.update_download_error, exception);
                }
            });
        } catch (RejectedExecutionException ignored) {
            // The fragment is already being destroyed.
        }
    }

    private void postUpdateProgress(int percent) {
        Activity activity = getActivity();
        if (activity == null) {
            return;
        }
        activity.runOnUiThread(() -> {
            if (updateState != UpdateState.DOWNLOADING) {
                return;
            }
            updateDownloadPercent = percent;
            renderUpdateState();
        });
    }

    private void postUpdateDownloaded(File file) {
        Activity activity = getActivity();
        if (activity == null) {
            return;
        }
        activity.runOnUiThread(() -> {
            if (!isAdded()) {
                return;
            }
            downloadedUpdateFile = file;
            updateState = UpdateState.READY;
            renderUpdateState();
            installUpdateFile(file);
        });
    }

    private void postUpdateError(int messageRes, Exception exception) {
        Activity activity = getActivity();
        if (activity == null) {
            return;
        }
        activity.runOnUiThread(() -> {
            if (!isAdded()) {
                return;
            }
            String message = exception.getMessage();
            if (TextUtils.isEmpty(message)) {
                message = exception.getClass().getSimpleName();
            }
            updateStatusDetail = getString(messageRes, message);
            updateState = UpdateState.ERROR;
            renderUpdateState();
        });
    }

    private void sendUpdateReport() {
        final DiagnosticLog log = updateLog;
        if (log == null) {
            return;
        }
        final Context context = requireContext();
        final Context appContext = context.getApplicationContext();
        UiToast.show(context, context.getString(R.string.network_diag_report_sending),
                Toast.LENGTH_SHORT);
        try {
            updateExecutor.execute(() -> {
                boolean sent = false;
                try {
                    sent = CrashReporter.sendDiagnosticLog(appContext, log.encoded());
                } catch (Throwable throwable) {
                    log.throwable("update report send failed", throwable);
                }
                final boolean result = sent;
                Activity activity = getActivity();
                if (activity == null) {
                    return;
                }
                activity.runOnUiThread(() -> {
                    if (!isAdded()) {
                        return;
                    }
                    UiToast.show(requireContext(), getString(result
                                    ? R.string.network_diag_report_sent
                                    : R.string.network_diag_report_send_failed),
                            Toast.LENGTH_LONG);
                });
            });
        } catch (RejectedExecutionException ignored) {
            // The fragment is already being destroyed.
        }
    }

    private void exportUpdateReport() {
        final DiagnosticLog log = updateLog;
        if (log == null) {
            return;
        }
        final Context appContext = requireContext().getApplicationContext();
        try {
            updateExecutor.execute(() -> {
                File exported = null;
                try {
                    exported = log.export(appContext);
                } catch (Throwable throwable) {
                    log.throwable("update report export failed", throwable);
                }
                final File file = exported;
                Activity activity = getActivity();
                if (activity == null) {
                    return;
                }
                activity.runOnUiThread(() -> {
                    if (!isAdded()) {
                        return;
                    }
                    if (file == null) {
                        UiToast.show(requireContext(),
                                getString(R.string.network_diag_report_export_failed),
                                Toast.LENGTH_LONG);
                        return;
                    }
                    shareUpdateReport(file);
                });
            });
        } catch (RejectedExecutionException ignored) {
            // The fragment is already being destroyed.
        }
    }

    private void shareUpdateReport(File file) {
        Context context = requireContext();
        try {
            Uri uri = FileProvider.getUriForFile(context,
                    context.getPackageName() + ".fileprovider", file);
            Intent send = new Intent(Intent.ACTION_SEND)
                    .setType("text/plain")
                    .putExtra(Intent.EXTRA_STREAM, uri)
                    .putExtra(Intent.EXTRA_SUBJECT, context.getString(
                            R.string.network_diag_report_subject, BuildConfig.VERSION_NAME))
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            send.setClipData(ClipData.newUri(context.getContentResolver(), "diagnostics", uri));
            context.startActivity(Intent.createChooser(send,
                    context.getString(R.string.network_diag_report_export)));
        } catch (ActivityNotFoundException exception) {
            UiToast.show(context, context.getString(R.string.network_diag_report_no_app),
                    Toast.LENGTH_LONG);
        } catch (Exception exception) {
            UiToast.show(context, context.getString(R.string.network_diag_report_export_failed),
                    Toast.LENGTH_LONG);
        }
    }

    private void installUpdateFile(File file) {
        try {
            Uri uri = FileProvider.getUriForFile(requireContext(),
                    requireContext().getPackageName() + ".fileprovider", file);
            Intent intent = new Intent(Intent.ACTION_VIEW)
                    .setDataAndType(uri, "application/vnd.android.package-archive")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                            | Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(intent);
        } catch (Exception exception) {
            updateStatusDetail = getString(R.string.update_installer_unavailable);
            updateState = UpdateState.ERROR;
            renderUpdateState();
        }
    }

    private void configureSettingsFocus(DialogSettingsBinding b) {
        b.settingsUiScale.setNextFocusDownId(R.id.settings_font_value);
        blockKeys(b.settingsUiScale, KeyEvent.KEYCODE_DPAD_UP);

        b.settingsFontValue.setNextFocusUpId(R.id.settings_ui_scale);
        b.settingsFontValue.setNextFocusDownId(R.id.settings_color_scheme_value);
        blockHorizontalKeys(b.settingsFontValue);

        b.settingsColorSchemeValue.setNextFocusUpId(R.id.settings_font_value);
        b.settingsColorSchemeValue.setNextFocusDownId(R.id.settings_remember_section);
        blockHorizontalKeys(b.settingsColorSchemeValue);

        b.settingsRememberSection.setNextFocusUpId(R.id.settings_color_scheme_value);
        b.settingsRememberSection.setNextFocusDownId(R.id.settings_home_recommendations);
        blockHorizontalKeys(b.settingsRememberSection);

        b.settingsHomeRecommendations.setNextFocusUpId(R.id.settings_remember_section);
        b.settingsHomeRecommendations.setNextFocusDownId(R.id.settings_prefer_torrserve);
        blockHorizontalKeys(b.settingsHomeRecommendations);

        b.settingsPreferTorrserve.setNextFocusUpId(R.id.settings_home_recommendations);
        b.settingsPreferTorrserve.setNextFocusDownId(R.id.settings_mirror_value);
        blockHorizontalKeys(b.settingsPreferTorrserve);

        b.settingsMirrorValue.setNextFocusUpId(R.id.settings_prefer_torrserve);
        b.settingsMirrorValue.setNextFocusDownId(R.id.settings_dns_value);
        blockHorizontalKeys(b.settingsMirrorValue);

        b.settingsDnsValue.setNextFocusUpId(R.id.settings_mirror_value);
        b.settingsDnsValue.setNextFocusDownId(R.id.settings_custom_dns_primary);
        blockHorizontalKeys(b.settingsDnsValue);

        b.settingsCustomDnsPrimary.setNextFocusUpId(R.id.settings_dns_value);
        b.settingsCustomDnsPrimary.setNextFocusDownId(R.id.settings_custom_dns_secondary);
        b.settingsCustomDnsSecondary.setNextFocusUpId(R.id.settings_custom_dns_primary);
        b.settingsCustomDnsSecondary.setNextFocusDownId(R.id.settings_auto_sni);

        b.settingsAutoSni.setNextFocusUpId(R.id.settings_custom_dns_secondary);
        b.settingsAutoSni.setNextFocusDownId(R.id.settings_proxy_type_value);

        b.settingsProxyTypeValue.setNextFocusUpId(R.id.settings_auto_sni);
        b.settingsProxyTypeValue.setNextFocusDownId(R.id.settings_proxy_host);
        blockHorizontalKeys(b.settingsProxyTypeValue);

        b.settingsProxyHost.setNextFocusUpId(R.id.settings_proxy_type_value);
        b.settingsProxyHost.setNextFocusDownId(R.id.settings_proxy_port);
        b.settingsProxyPort.setNextFocusUpId(R.id.settings_proxy_host);
        b.settingsProxyPort.setNextFocusDownId(R.id.settings_proxy_username);
        b.settingsProxyUsername.setNextFocusUpId(R.id.settings_proxy_port);
        b.settingsProxyUsername.setNextFocusDownId(R.id.settings_proxy_password);
        b.settingsProxyPassword.setNextFocusUpId(R.id.settings_proxy_username);
        b.settingsProxyPassword.setNextFocusDownId(R.id.settings_tls_trust_all);

        b.settingsTlsTrustAll.setNextFocusUpId(R.id.settings_proxy_password);
        b.settingsTlsTrustAll.setNextFocusDownId(R.id.settings_network_diagnose);

        b.settingsNetworkDiagnose.setNextFocusUpId(R.id.settings_tls_trust_all);
        b.settingsNetworkDiagnose.setNextFocusDownId(R.id.settings_history_clear);
        b.settingsNetworkDiagnose.setNextFocusRightId(R.id.settings_network_apply);
        blockKeys(b.settingsNetworkDiagnose, KeyEvent.KEYCODE_DPAD_LEFT);

        b.settingsNetworkApply.setNextFocusUpId(R.id.settings_tls_trust_all);
        b.settingsNetworkApply.setNextFocusDownId(R.id.settings_history_clear);
        b.settingsNetworkApply.setNextFocusLeftId(R.id.settings_network_diagnose);
        blockKeys(b.settingsNetworkApply, KeyEvent.KEYCODE_DPAD_RIGHT);

        b.settingsHistoryClear.setNextFocusUpId(R.id.settings_network_apply);
        b.settingsHistoryClear.setNextFocusDownId(R.id.settings_restore_sections);
        blockHorizontalKeys(b.settingsHistoryClear);

        b.settingsRestoreSections.setNextFocusUpId(R.id.settings_history_clear);
        b.settingsRestoreSections.setNextFocusDownId(R.id.settings_db_check);
        blockHorizontalKeys(b.settingsRestoreSections);

        b.settingsDbCheck.setNextFocusUpId(R.id.settings_restore_sections);
        b.settingsDbCheck.setNextFocusDownId(R.id.settings_language_value);
        blockHorizontalKeys(b.settingsDbCheck);

        b.settingsLanguageValue.setNextFocusUpId(R.id.settings_db_check);
        b.settingsLanguageValue.setNextFocusDownId(R.id.settings_update_check);
        blockHorizontalKeys(b.settingsLanguageValue);

        b.settingsUpdateCheck.setNextFocusUpId(R.id.settings_language_value);
        b.settingsUpdateCheck.setNextFocusDownId(R.id.settings_web_remote_switch);
        b.settingsUpdateCheck.setNextFocusRightId(R.id.settings_update_install);
        b.settingsUpdateCheck.setOnKeyListener((view, keyCode, event) -> {
            if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT) {
                return true;
            }
            return keyCode == KeyEvent.KEYCODE_DPAD_RIGHT
                    && b.settingsUpdateInstall.getVisibility() != View.VISIBLE;
        });

        b.settingsUpdateInstall.setNextFocusUpId(R.id.settings_language_value);
        b.settingsUpdateInstall.setNextFocusDownId(R.id.settings_web_remote_switch);
        b.settingsUpdateInstall.setNextFocusLeftId(R.id.settings_update_check);
        blockKeys(b.settingsUpdateInstall, KeyEvent.KEYCODE_DPAD_RIGHT);

        b.settingsWebRemoteSwitch.setNextFocusUpId(R.id.settings_language_value);
        blockHorizontalKeys(b.settingsWebRemoteSwitch);
        b.settingsWebRemoteQrButton.setNextFocusUpId(R.id.settings_web_remote_switch);
        b.settingsWebRemoteQrButton.setNextFocusDownId(R.id.settings_web_remote_copy);
        blockHorizontalKeys(b.settingsWebRemoteQrButton);
        b.settingsWebRemoteCopy.setNextFocusUpId(R.id.settings_web_remote_qr_button);
        b.settingsWebRemoteCopy.setNextFocusDownId(R.id.settings_web_remote_regenerate);
        blockKeys(b.settingsWebRemoteCopy, KeyEvent.KEYCODE_DPAD_LEFT,
                KeyEvent.KEYCODE_DPAD_RIGHT);
        b.settingsWebRemoteRegenerate.setNextFocusUpId(R.id.settings_web_remote_copy);
        b.settingsWebRemoteRegenerate.setNextFocusDownId(R.id.settings_repository_qr_button);
        blockKeys(b.settingsWebRemoteRegenerate, KeyEvent.KEYCODE_DPAD_LEFT,
                KeyEvent.KEYCODE_DPAD_RIGHT);

        b.settingsRepositoryQrButton.setNextFocusDownId(R.id.settings_topic_qr_button);
        blockHorizontalKeys(b.settingsRepositoryQrButton);
        b.settingsTopicQrButton.setNextFocusUpId(R.id.settings_repository_qr_button);
        b.settingsTopicQrButton.setNextFocusDownId(R.id.settings_web_remote_notices);
        blockHorizontalKeys(b.settingsTopicQrButton);
        b.settingsWebRemoteNotices.setNextFocusUpId(R.id.settings_topic_qr_button);
        b.settingsWebRemoteNotices.setNextFocusDownId(R.id.settings_close);
        blockHorizontalKeys(b.settingsWebRemoteNotices);

        b.settingsClose.setNextFocusUpId(R.id.settings_web_remote_notices);
        blockKeys(b.settingsClose, KeyEvent.KEYCODE_DPAD_DOWN,
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT);
    }

    private void updateSettingsFocusTargets(DialogSettingsBinding b) {
        if (b == null) {
            return;
        }
        boolean hasHistory = false;
        try {
            hasHistory = watchHistoryStore != null && watchHistoryStore.hasAny();
        } catch (RuntimeException ignored) {
            // Opening settings must survive a broken local database.
        }
        boolean hasHidden = sectionState != null && sectionState.hasHiddenSections();

        int networkDown = R.id.settings_db_check;
        if (hasHistory) {
            networkDown = R.id.settings_history_clear;
        } else if (hasHidden) {
            networkDown = R.id.settings_restore_sections;
        }
        boolean reportVisible = b.settingsNetworkReportRow.getVisibility() == View.VISIBLE;
        int afterNetwork = reportVisible ? R.id.settings_network_report_send : networkDown;
        b.settingsNetworkDiagnose.setNextFocusDownId(afterNetwork);
        b.settingsNetworkApply.setNextFocusDownId(afterNetwork);

        b.settingsNetworkReportSend.setNextFocusUpId(R.id.settings_network_diagnose);
        b.settingsNetworkReportSend.setNextFocusDownId(networkDown);
        b.settingsNetworkReportSend.setNextFocusRightId(R.id.settings_network_report_export);
        blockKeys(b.settingsNetworkReportSend, KeyEvent.KEYCODE_DPAD_LEFT);
        b.settingsNetworkReportExport.setNextFocusUpId(R.id.settings_network_apply);
        b.settingsNetworkReportExport.setNextFocusDownId(networkDown);
        b.settingsNetworkReportExport.setNextFocusLeftId(R.id.settings_network_report_send);
        blockKeys(b.settingsNetworkReportExport, KeyEvent.KEYCODE_DPAD_RIGHT);

        b.settingsRestoreSections.setNextFocusUpId(hasHistory
                ? R.id.settings_history_clear : R.id.settings_network_apply);
        b.settingsRestoreSections.setNextFocusDownId(R.id.settings_db_check);
        b.settingsHistoryClear.setNextFocusDownId(hasHidden
                ? R.id.settings_restore_sections : R.id.settings_db_check);

        b.settingsDbCheck.setNextFocusUpId(hasHidden
                ? R.id.settings_restore_sections
                : (hasHistory ? R.id.settings_history_clear : R.id.settings_network_apply));
        b.settingsLanguageValue.setNextFocusUpId(R.id.settings_db_check);

        boolean remoteEnabled = WebRemoteSettings.isEnabled(requireContext());
        int firstAfterUpdate = remoteEnabled
                ? R.id.settings_web_remote_switch : R.id.settings_repository_qr_button;
        b.settingsUpdateCheck.setNextFocusDownId(firstAfterUpdate);
        b.settingsUpdateInstall.setNextFocusDownId(firstAfterUpdate);
        b.settingsWebRemoteSwitch.setNextFocusUpId(
                b.settingsUpdateInstall.getVisibility() == View.VISIBLE
                        ? R.id.settings_update_install : R.id.settings_update_check);
        b.settingsWebRemoteSwitch.setNextFocusDownId(remoteEnabled
                ? R.id.settings_web_remote_qr_button : R.id.settings_repository_qr_button);
        b.settingsRepositoryQrButton.setNextFocusUpId(remoteEnabled
                ? R.id.settings_web_remote_regenerate : R.id.settings_web_remote_switch);
    }

    /** Recomputes visibility-dependent focus links after the network diagnostics UI changes. */
    void refreshSettingsFocusTargets() {
        if (settingsVisible) {
            updateSettingsFocusTargets(settingsBinding);
        }
    }

    private static void blockHorizontalKeys(View view) {
        blockKeys(view, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT);
    }

    private static void blockKeys(View view, int... keyCodes) {
        view.setOnKeyListener((v, keyCode, event) -> {
            for (int blocked : keyCodes) {
                if (keyCode == blocked) {
                    return true;
                }
            }
            return false;
        });
    }

    private void focusSettingsPanel(DialogSettingsBinding dialogBinding) {
        if (!settingsVisible || binding == null) {
            return;
        }
        if (updateBlockOverlay != null
                && updateBlockOverlay.getVisibility() == View.VISIBLE) {
            updateBlockOverlay.requestFocus();
            return;
        }
        if (!dialogBinding.settingsUiScale.requestFocus()) {
            dialogBinding.settingsFontValue.requestFocus();
        }
    }

    private void hideSettingsPanel(boolean restoreCategory) {
        if (!settingsVisible || binding == null) {
            return;
        }
        settingsVisible = false;
        // settingsBinding/overlay stay: the panel is cached and rebuilt views would
        // reintroduce the rail-lag inflate cost on every settings focus.
        expandCategoryPanel();
        binding.torrentList.setVisibility(torrentVisibilityBeforeSettings);
        binding.emptyState.setVisibility(emptyVisibilityBeforeSettings);
        binding.pageContainer.setVisibility(pageVisibilityBeforeSettings);
        binding.searchPanel.setVisibility(searchVisibilityBeforeSettings);
        binding.contentLoading.setVisibility(contentLoadPending
                ? View.VISIBLE : View.GONE);
        if (contentLoadPending) {
            startContentLoadingAnimation();
        } else {
            stopContentLoadingAnimation();
        }
        binding.categoryList.setNextFocusRightId(R.id.torrent_list);
        if (pendingEmptyStateMessage >= 0) {
            showEmptyState(pendingEmptyStateMessage);
            pendingEmptyStateMessage = -1;
        }
        categoryAdapter.select(currentSection);
        if (!restoreCategory) {
            binding.settingsPanel.setVisibility(View.GONE);
            return;
        }
        // Move focus back to the rail before hiding the panel. Hiding a focused descendant
        // first would let the framework pick a fallback focus target and trigger an
        // unrelated section load.
        final Runnable hidePanel = () -> {
            if (binding != null && !settingsVisible) {
                binding.settingsPanel.setVisibility(View.GONE);
                if (problemBanner != ProblemBanner.NONE) {
                    binding.networkProblemBanner.setVisibility(View.VISIBLE);
                    View first = binding.networkProblemRetry.getVisibility() == View.VISIBLE
                            ? binding.networkProblemRetry : binding.networkProblemCheck;
                    requestProblemFocus(first, 0);
                }
            }
        };
        focusCategory(currentSection, hidePanel);
        binding.settingsPanel.postDelayed(hidePanel, 250);
    }

    void showTrackedDialog(Dialog dialog, @Nullable Runnable onDismiss) {
        if (!viewReady || binding == null || !isAdded() || dialog.isShowing()) {
            return;
        }
        final View invokingView = binding.getRoot().findFocus();
        shownDialogs.add(dialog);
        try {
            DialogBackAdapter.show(this, dialog, () -> {
                shownDialogs.remove(dialog);
                if (onDismiss != null) {
                    onDismiss.run();
                }
                if (viewReady && invokingView != null && invokingView.isAttachedToWindow()) {
                    invokingView.requestFocus();
                }
            });
        } catch (RuntimeException exception) {
            shownDialogs.remove(dialog);
            throw exception;
        }
    }

    private static List<Object> sortLabels(Context context) {
        List<Object> labels = new ArrayList<>();
        for (TorrentSort sort : SORTS) {
            labels.add(sortLabel(context, sort));
        }
        return labels;
    }

    private static String sortLabel(Context context, TorrentSort sort) {
        switch (sort) {
            case NEWEST_ASC:
                return context.getString(R.string.sort_oldest);
            case LEECHERS:
                return context.getString(R.string.sort_leechers);
            case SIZE_DESC:
                return context.getString(R.string.sort_size_desc);
            case SIZE_ASC:
                return context.getString(R.string.sort_size_asc);
            case NEWEST_DESC:
                return context.getString(R.string.sort_newest);
            case SEEDERS:
            default:
                return context.getString(R.string.sort_seeders);
        }
    }

    private void selectSearchSort(TorrentSort sort, Runnable renderSelection) {
        if (sort == searchSort) {
            return;
        }
        searchSort = sort;
        requireContext().getSharedPreferences(PREFS_UI, requireContext().MODE_PRIVATE)
                .edit().putString(PREF_SEARCH_SORT, sort.name()).apply();
        renderSelection.run();
        if (currentSection.isSearch()) {
            loadSection(currentSection, false);
        }
    }

    private void selectScale(UiScale scale) {
        AppearanceState.INSTANCE.setScale(scale);
    }

    /** Runs SQLite integrity check off the UI thread and reports the outcome. */
    private void checkDatabase() {
        final android.app.Activity activity = getActivity();
        if (activity == null) {
            return;
        }
        final android.content.Context context = activity.getApplicationContext();
        showToast(R.string.db_check_running);
        try {
            localExecutor.execute(() -> {
                final TorrentDatabaseHelper.CheckResult result;
                try {
                    result = TorrentDatabaseHelper.getInstance(context).checkAndRepair();
                } catch (RuntimeException exception) {
                    String detail = exception.getMessage() == null
                            ? "" : exception.getMessage();
                    activity.runOnUiThread(() -> {
                        if (isAdded()) {
                            showToast(getString(R.string.db_check_failed, detail));
                        }
                    });
                    return;
                }
                activity.runOnUiThread(() -> {
                    if (!isAdded()) {
                        return;
                    }
                    if (result.ok) {
                        showToast(result.repaired
                                ? R.string.db_check_repaired : R.string.db_check_ok);
                    } else {
                        String detail = result.detail.split("\\n", 2)[0];
                        showToast(getString(R.string.db_check_failed, detail));
                    }
                });
            });
        } catch (RejectedExecutionException ignored) {
            // The fragment is already being destroyed.
        }
    }

    private void confirmClearHistory(Runnable updateHistoryButton) {
        AlertDialog confirmDialog = new AlertDialog.Builder(requireContext())
                .setTitle(R.string.watch_history_clear_title)
                .setMessage(R.string.watch_history_clear_message)
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.watch_history_clear_confirm, (dialog, which) -> {
                final boolean cleared;
                try {
                    cleared = watchHistoryStore.clear();
                } catch (RuntimeException exception) {
                    handleLocalStoreFailure(exception);
                    return;
                }
                if (cleared) {
                    historyCache = new ArrayList<>();
                    if (currentSection.isHistory()) {
                            commitLocalList(RutorSection.HISTORY,
                                    new ArrayList<>(), -1, false);
                            focusCategory(RutorSection.HISTORY);
                        }
                        homeChannelsManager.syncAsync();
                        showToast(R.string.watch_history_cleared);
                    }
                    updateHistoryButton.run();
                })
                .create();
        DialogSettingsBinding settings = settingsBinding;
        confirmDialog.setOnDismissListener(dialog -> {
            if (settings != null && settingsVisible && settingsBinding == settings
                    && !settings.settingsHistoryClear.isEnabled()) {
                settings.settingsLanguageValue.requestFocus();
            }
        });
        showTrackedDialog(confirmDialog, null);
        UiApplier.INSTANCE.trackDialog(confirmDialog);
        FullscreenActivity.applyFullscreen(confirmDialog.getWindow());
    }

    private void showEmptyState(int messageRes) {
        if (binding == null) {
            return;
        }
        if (settingsVisible) {
            pendingEmptyStateMessage = messageRes;
            return;
        }
        boolean show = messageRes != 0;
        binding.torrentList.setVisibility(show ? View.GONE : View.VISIBLE);
        binding.emptyState.setVisibility(show ? View.VISIBLE : View.GONE);
        if (show) {
            binding.emptyState.setText(messageRes);
        }
    }

    /** Shows the centered spinner while the settled section fetches its first page. */
    private void showContentLoading(boolean show) {
        if (binding == null) {
            return;
        }
        if (show && settingsVisible) {
            // The settings panel covers the content area; hideSettingsPanel re-shows
            // the indicator when the load is still pending.
            return;
        }
        binding.contentLoading.setVisibility(show ? View.VISIBLE : View.GONE);
        if (show) {
            binding.torrentList.setVisibility(View.GONE);
            binding.emptyState.setVisibility(View.GONE);
            startContentLoadingAnimation();
        } else {
            stopContentLoadingAnimation();
        }
    }

    private void startContentLoadingAnimation() {
        if (contentLoadingAnimator == null || contentLoadingAnimator.isStarted()) {
            return;
        }
        binding.contentLoadingIcon.setRotation(0f);
        contentLoadingAnimator.start();
    }

    private void stopContentLoadingAnimation() {
        if (contentLoadingAnimator != null) {
            contentLoadingAnimator.cancel();
        }
        if (binding != null) {
            binding.contentLoadingIcon.setRotation(0f);
        }
    }

    private void showToast(int messageRes) {
        if (getContext() != null) {
            UiToast.show(requireContext(), getString(messageRes), android.widget.Toast.LENGTH_SHORT);
        }
    }

    private void showToast(String message) {
        if (getContext() != null) {
            UiToast.show(requireContext(), message, android.widget.Toast.LENGTH_LONG);
        }
    }

    @Override
    public void onResume() {
        super.onResume();
        if (!viewReady || binding == null) {
            return;
        }
        torrentAdapter.notifyItemRangeChanged(0, torrentAdapter.getItemCount());
        refreshSearchHistorySuggestions();
        // Details screens and background enrichment may have written the stores.
        invalidateLocalCaches();
        if (!firstResume) {
            if (currentSection.isFavorites() || currentSection.isHistory()) {
                loadLocalSection(currentSection, loadGeneration, false);
            }
        }
        firstResume = false;
        binding.categoryPanel.post(this::updateCategoryPanelWidth);
    }

    @Override
    public void onSaveInstanceState(@NonNull Bundle outState) {
        outState.putString(STATE_SECTION, currentSection.name());
        outState.putString(STATE_QUERY, currentQuery);
        outState.putBoolean(STATE_SETTINGS, settingsVisible);
        outState.putString(STATE_STARTUP, startupState.name());
        outState.putInt(STATE_PROBLEM, problemMessageRes);
        outState.putString(STATE_PROBLEM_MODE, problemBanner.name());
        super.onSaveInstanceState(outState);
    }

    @Override
    public void onPause() {
        destroySpeechRecognizer();
        super.onPause();
    }

    @Override
    public void onDestroyView() {
        destroySpeechRecognizer();
        startupCancel.set(true);
        startupGeneration++;
        Future<?> pendingStartup = startupFuture;
        startupFuture = null;
        if (pendingStartup != null) {
            pendingStartup.cancel(true);
        }
        startupState = StartupState.IDLE;
        stopStartupAnimation();
        stopStartupTicker();
        updateLog = null;
        cancelPendingFocusLoad();
        loadGeneration++;
        viewReady = false;
        firstResume = true;
        AppearanceState.INSTANCE.removeListener(appearanceListener);
        for (Dialog dialog : new ArrayList<>(shownDialogs)) {
            dialog.dismiss();
        }
        shownDialogs.clear();
        settingsVisible = false;
        settingsBinding = null;
        updateBlockOverlay = null;
        updateBlockMessage = null;
        if (binding != null) {
            binding.getRoot().getViewTreeObserver()
                    .removeOnGlobalFocusChangeListener(focusChangeListener);
            binding.categoryPanel.animate().cancel();
        }
        categoryPanelCollapsed = false;
        categoryFocusEnabled = false;
        reloadCurrentSectionOnEnter = false;
        lastFocusedTorrentPosition = 0;
        pendingContentFocus = false;
        contentReadyForSection = false;
        categoryPanelExpandedWidth = 0;
        sectionMoveMode = false;
        movingSection = null;
        pendingMoveSection = null;
        pendingHideSection = null;
        sectionState = null;
        visibleSections.clear();
        stopContentLoadingAnimation();
        contentLoadingAnimator = null;
        binding = null;
        super.onDestroyView();
    }

    @Override
    public void onDestroy() {
        destroySpeechRecognizer();
        executor.shutdownNow();
        localExecutor.shutdownNow();
        updateExecutor.shutdownNow();
        super.onDestroy();
    }

    private static String nullableString(String value) {
        return value == null ? "" : value;
    }

}
