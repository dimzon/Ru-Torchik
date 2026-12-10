(function () {
    'use strict';

    var dom = {};
    var config = null;
    var tab = 'catalog';
    var categoryId = null;
    var TOP_CATEGORY = -1;
    var searchCategories = [];
    var sort = 0;
    var page = 0;
    var items = [];
    var hasMore = false;
    var loading = false;
    var loadGeneration = 0;
    var currentItem = null;
    var lastRoute = '';

    function byId(id) {
        return document.getElementById(id);
    }

    function label(key, fallback) {
        return (config && config.labels && config.labels[key]) || fallback || key;
    }

    function firstCategoryId() {
        var sections = (config && config.sections) || [];
        for (var i = 0; i < sections.length; i++) {
            if (sections[i].kind === 'top') {
                return TOP_CATEGORY;
            }
        }
        for (var j = 0; j < sections.length; j++) {
            if (sections[j].kind === 'category' && sections[j].categoryId > 0) {
                return sections[j].categoryId;
            }
        }
        return 0;
    }

    function setStatus(text, isError) {
        dom.status.textContent = text || '';
        dom.status.classList.toggle('error', !!isError);
    }

    function request(path, options) {
        var init = Object.assign({ cache: 'no-store' }, options || {});
        return fetch(path, init).then(function (response) {
            if (!response.ok) {
                throw new Error('HTTP ' + response.status);
            }
            return response.json();
        }).then(function (json) {
            if (json && json.ok === false) {
                throw new Error(json.error || 'error');
            }
            return json;
        });
    }

    function post(path, params) {
        var body = new URLSearchParams();
        Object.keys(params).forEach(function (key) {
            body.append(key, params[key]);
        });
        return request(path, {
            method: 'POST',
            headers: { 'Content-Type': 'application/x-www-form-urlencoded;charset=UTF-8' },
            body: body.toString()
        });
    }

    function imageUrl(url) {
        return 'api/image?url=' + encodeURIComponent(url);
    }

    function routeHash() {
        if (!dom.detailsView.hidden && currentItem) {
            return '#/torrent/' + currentItem.id;
        }
        var parts = ['#/' + tab];
        if (tab === 'catalog') {
            if (categoryId === TOP_CATEGORY) {
                parts.push('top');
            } else if (categoryId > 0) {
                parts.push('category/' + categoryId);
            }
        }
        if (tab === 'search') {
            var query = dom.searchInput.value.trim();
            if (query) {
                parts.push('q/' + encodeURIComponent(query));
            }
            if (searchCategories.length) {
                parts.push('cats/' + searchCategories.join(','));
            }
        }
        parts.push('sort/' + sort);
        return parts.join('/');
    }

    function pushRoute() {
        var hash = routeHash();
        if (location.hash !== hash) {
            lastRoute = hash;
            location.hash = hash;
        }
    }

    function applyRoute() {
        var hash = location.hash || '#/catalog/sort/0';
        if (hash === lastRoute) {
            return;
        }
        lastRoute = hash;
        var parts = hash.replace(/^#\/?/, '').split('/');
        if (parts[0] === 'torrent') {
            var id = parseInt(parts[1], 10) || 0;
            if (id <= 0) {
                return;
            }
            var found = null;
            for (var index = 0; index < items.length; index++) {
                if (items[index].id === id) {
                    found = items[index];
                    break;
                }
            }
            openDetails(found || { id: id, title: '' }, false);
            return;
        }
        var nextTab = ['catalog', 'search', 'favorites', 'history'].indexOf(parts[0]) >= 0
                ? parts[0] : 'catalog';
        categoryId = 0;
        searchCategories = [];
        sort = 0;
        var query = '';
        for (var i = 1; i < parts.length; i++) {
            var token = parts[i];
            var value = i + 1 < parts.length ? parts[i + 1] : '';
            if (token === 'cats') {
                searchCategories = value.split(',')
                        .map(function (item) { return parseInt(item, 10); })
                        .filter(function (item) { return item > 0; });
                i++;
            } else if (token === 'category') {
                categoryId = parseInt(value, 10) || null;
                i++;
            } else if (token === 'top') {
                categoryId = TOP_CATEGORY;
                i++;
            } else if (token === 'q') {
                query = decodeURIComponent(value);
                i++;
            } else if (token === 'sort') {
                sort = parseInt(value, 10) || 0;
                i++;
            }
        }
        if (nextTab === 'catalog' && categoryId <= 0) {
            categoryId = firstCategoryId();
        }
        dom.searchInput.value = query;
        dom.sortSelect.value = String(sort);
        dom.menuButton.setAttribute('aria-label', label('sections'));
        selectTab(nextTab, false);
    }

    function make(tag, className, text) {
        var node = document.createElement(tag);
        if (className) {
            node.className = className;
        }
        if (text !== undefined && text !== null) {
            node.textContent = text;
        }
        return node;
    }

    function actor(item, className, text, handler) {
        var button = make('button', className, text);
        button.type = 'button';
        button.addEventListener('click', function (event) {
            event.stopPropagation();
            handler();
        });
        return button;
    }

    function renderTabs() {
        var buttons = dom.tabs.querySelectorAll('button');
        Array.prototype.forEach.call(buttons, function (button) {
            var name = button.getAttribute('data-tab');
            button.textContent = label(name);
            button.classList.toggle('selected', name === tab);
        });
    }

    function isCategorySelected(id) {
        return tab === 'search'
                ? searchCategories.indexOf(id) >= 0 : categoryId === id;
    }

    function toggleCategory(id) {
        if (tab === 'search') {
            var index = searchCategories.indexOf(id);
            if (index >= 0) {
                searchCategories.splice(index, 1);
            } else {
                searchCategories.push(id);
            }
        } else {
            categoryId = id;
        }
        updateSortVisibility();
        renderChips();
        reload();
        pushRoute();
    }

    function updateSortVisibility() {
        var catalogTop = tab === 'catalog' && categoryId === TOP_CATEGORY;
        dom.sortPanel.hidden = (tab !== 'catalog' && tab !== 'search') || catalogTop;
    }

    function renderChips() {
        dom.chips.innerHTML = '';
        if (!config || !config.categories) {
            return;
        }
        (config.sections || []).forEach(function (section) {
            var id;
            if (section.kind === 'top') {
                if (tab !== 'catalog') {
                    return;
                }
                id = TOP_CATEGORY;
            } else if (section.kind === 'category') {
                id = section.categoryId;
            } else {
                return;
            }
            dom.chips.appendChild(actor(null,
                    isCategorySelected(id) ? 'selected' : '',
                    section.label, function () {
                        toggleCategory(id);
                    }));
        });
    }

    function renderSectionMenu() {
        var panel = dom.sectionMenuPanel;
        panel.innerHTML = '';
        var entries = [];
        (config && config.sections ? config.sections : []).forEach(function (section) {
            if (section.kind === 'category') {
                entries.push({
                    tab: 'catalog', category: section.categoryId, label: section.label
                });
            } else if (section.kind === 'top') {
                entries.push({
                    tab: 'catalog', category: TOP_CATEGORY, label: section.label
                });
            } else if (section.kind !== 'settings') {
                entries.push({
                    tab: section.kind, category: null, label: section.label
                });
            }
        });
        entries.forEach(function (entry) {
            var selected = entry.tab === tab && entry.category === categoryId;
            panel.appendChild(actor(null, selected ? 'selected' : '', entry.label, function () {
                dom.sectionMenu.hidden = true;
                categoryId = entry.category;
                selectTab(entry.tab);
            }));
        });
    }

    function renderSearchHistory() {
        request('api/search-history').then(function (queries) {
            if (tab !== 'search') {
                return;
            }
            var chips = dom.searchHistoryChips;
            chips.innerHTML = '';
            (queries || []).forEach(function (query) {
                chips.appendChild(actor(null, '', query, function () {
                    dom.searchInput.value = query;
                    reload();
                    pushRoute();
                }));
            });
            dom.searchHistory.hidden = !queries || !queries.length;
        }).catch(function () {
            dom.searchHistory.hidden = true;
        });
    }

    function renderSort() {
        dom.sortSelect.innerHTML = '';
        if (!config || !config.sorts) {
            return;
        }
        config.sorts.forEach(function (option) {
            var node = document.createElement('option');
            node.value = String(option.value);
            node.textContent = option.label;
            dom.sortSelect.appendChild(node);
        });
        dom.sortSelect.value = String(sort);
    }

    function renderList() {
        dom.items.innerHTML = '';
        dom.loadMore.hidden = !hasMore;
        if (!items.length) {
            var emptyKey = tab === 'favorites' ? 'favoritesEmpty'
                    : tab === 'history' ? 'historyEmpty'
                    : tab === 'search' ? 'searchEmpty' : 'noTorrents';
            dom.items.appendChild(make('div', 'empty', label(emptyKey)));
            return;
        }
        items.forEach(function (item) {
            dom.items.appendChild(torrentRow(item,
                    tab === 'history' || tab === 'favorites'));
        });
    }

    /** One renderer for catalog, search, local sections and related torrents. */
    function torrentRow(item, showRemove) {
        var row = make('div', 'item');
        var posterUrl = item.posterUrl || item.originalPosterUrl;
        if (posterUrl) {
            var poster = make('img', 'poster');
            poster.src = imageUrl(posterUrl);
            poster.alt = '';
            poster.loading = 'lazy';
            row.appendChild(poster);
        }
        var main = make('div', 'item-main');
        main.appendChild(make('div', 'item-title', item.title));
        var meta = [];
        if (item.size) {
            meta.push(item.size);
        }
        if (item.seeds) {
            meta.push(item.seeds + '▲');
        }
        if (item.leechers) {
            meta.push(item.leechers + '▼');
        }
        main.appendChild(make('div', 'item-meta', meta.join(' · ')));
        var actions = make('div', 'item-actions');
        var isFavorite = item.favorite;
        actions.appendChild(actor(null, 'favorite' + (isFavorite ? ' on' : ''),
                isFavorite ? '★' : '☆', function () {
                    toggleFavorite(item);
                }));
        actions.appendChild(actor(null, '', label('details'), function () {
            openDetails(item);
        }));
        if (showRemove) {
            actions.appendChild(actor(null, '', '×', function () {
                if (tab === 'history') {
                    removeHistory(item);
                } else {
                    toggleFavorite(item);
                }
            }));
        }
        main.appendChild(actions);
        row.appendChild(main);
        return row;
    }

    function load(append) {
        if (loading) {
            return;
        }
        var generation = ++loadGeneration;
        loading = true;
        setStatus(label('loading'));
        var params = { page: String(page), sort: String(sort) };
        if (tab === 'catalog') {
            if (categoryId === TOP_CATEGORY) {
                params.kind = 'top';
            } else {
                params.kind = 'category';
                if (categoryId > 0) {
                    params.category = String(categoryId);
                }
            }
        } else {
            params.kind = tab;
        }
        if (tab === 'search' && searchCategories.length) {
            params.categories = searchCategories.join(',');
        }
        if (tab === 'search') {
            params.q = dom.searchInput.value.trim();
            if (!params.q) {
                items = [];
                hasMore = false;
                loading = false;
                renderList();
                setStatus('');
                return;
            }
        }
        request('api/list?' + new URLSearchParams(params).toString()).then(function (data) {
            if (generation !== loadGeneration) {
                return;
            }
            var fresh = data.items || [];
            if (append) {
                var known = new Set(items.map(function (item) { return item.id; }));
                fresh = fresh.filter(function (item) { return !known.has(item.id); });
                items = items.concat(fresh);
            } else {
                items = fresh;
            }
            hasMore = !!data.hasMore;
            if (tab === 'search' && !append && page === 0) {
                renderSearchHistory();
            }
            renderList();
            setStatus('');
            loading = false;
        }).catch(function (error) {
            if (generation !== loadGeneration) {
                return;
            }
            loading = false;
            setStatus(label('error') + ': ' + error.message, true);
        });
    }

    function reload() {
        page = 0;
        items = [];
        hasMore = false;
        renderList();
        load(false);
    }

    function selectTab(next, push) {
        tab = next;
        if (tab === 'catalog' && (categoryId === null || categoryId === 0)) {
            categoryId = firstCategoryId();
        }
        currentItem = null;
        dom.detailsView.hidden = true;
        dom.listView.hidden = false;
        dom.backButton.hidden = true;
        dom.title.textContent = label(tab);
        dom.searchPanel.hidden = tab !== 'search';
        dom.chips.hidden = tab !== 'catalog' && tab !== 'search';
        updateSortVisibility();
        renderTabs();
        renderChips();
        if (tab === 'search') {
            renderSearchHistory();
        } else {
            dom.searchHistory.hidden = true;
        }
        reload();
        if (push !== false) {
            pushRoute();
        }
    }

    function openDetails(item, push) {
        currentItem = item;
        setStatus(label('loading'));
        request('api/details?id=' + item.id).then(function (data) {
            renderDetails(data);
            if (push !== false) {
                pushRoute();
            }
            setStatus('');
        }).catch(function (error) {
            setStatus(label('error') + ': ' + error.message, true);
        });
    }

    function renderDetails(data) {
        var view = dom.detailsView;
        view.innerHTML = '';
        view.appendChild(make('h2', '', data.title || ''));

        if (data.posterUrl) {
            var poster = make('img', 'details-poster');
            poster.src = imageUrl(data.posterUrl);
            poster.alt = '';
            view.appendChild(poster);
        }

        var meta = [];
        if (data.size) {
            meta.push(label('size', 'Size').replace('%1$s', data.size));
        }
        if (data.added) {
            meta.push(label('added', 'Added').replace('%1$s', data.added));
        }
        if (data.seeds) {
            meta.push(data.seeds + '▲');
        }
        if (data.leechers) {
            meta.push(data.leechers + '▼');
        }
        if (data.rating) {
            meta.push(data.rating);
        }
        if (meta.length) {
            view.appendChild(make('div', 'details-meta', meta.join(' · ')));
        }

        var actions = make('div', 'details-actions');
        if (data.hasMagnet) {
            actions.appendChild(actor(null, 'primary', label('watch'), function () {
                play(currentItem);
            }));
        } else {
            actions.appendChild(make('div', 'empty', label('noMagnet')));
        }
        var isFavorite = !!data.favorite;
        actions.appendChild(actor(null, 'favorite' + (isFavorite ? ' on' : ''),
                isFavorite ? label('removeFavorite') : label('addFavorite'), function () {
                    toggleFavorite(currentItem);
                }));
        view.appendChild(actions);

        view.appendChild(make('h3', 'section-title', label('description')));
        var description = make('div', 'description');
        description.innerHTML = data.description || '';
        view.appendChild(description);

        if (data.related && data.related.length) {
            view.appendChild(make('h3', 'section-title', label('related')));
            var relatedList = make('div', 'items');
            data.related.forEach(function (related) {
                relatedList.appendChild(torrentRow(related, false));
            });
            view.appendChild(relatedList);
        }

        view.appendChild(make('h3', 'section-title', label('comments')));
        if (!data.comments || !data.comments.length) {
            view.appendChild(make('div', 'empty', label('commentsMissing')));
        } else {
            data.comments.forEach(function (comment) {
                var node = make('div', 'comment');
                var head = [comment.author, comment.date, comment.rating]
                        .filter(function (value) { return !!value; }).join(' · ');
                node.appendChild(make('div', 'comment-head', head));
                node.appendChild(make('div', 'comment-text', comment.text));
                view.appendChild(node);
            });
        }

        dom.listView.hidden = true;
        view.hidden = false;
        dom.backButton.hidden = false;
        dom.title.textContent = data.title || label('details');
    }

    function toggleFavorite(item) {
        if (!item) {
            return;
        }
        post('api/favorite', { id: item.id, item: JSON.stringify(item) }).then(function (result) {
            item.favorite = result.favorite;
            if (currentItem && currentItem.id === item.id) {
                currentItem.favorite = result.favorite;
            }
            if (tab === 'favorites') {
                reload();
            } else {
                renderList();
            }
            if (currentItem && currentItem.id === item.id
                    && !dom.detailsView.hidden) {
                renderDetailsFromCurrent();
            }
        }).catch(function (error) {
            setStatus(label('error') + ': ' + error.message, true);
        });
    }

    function renderDetailsFromCurrent() {
        if (!currentItem) {
            return;
        }
        request('api/details?id=' + currentItem.id)
                .then(renderDetails).catch(function (error) {
                    setStatus(label('error') + ': ' + error.message, true);
                });
    }

    function removeHistory(item) {
        post('api/history/remove', { id: item.id }).then(reload)
                .catch(function (error) {
                    setStatus(label('error') + ': ' + error.message, true);
                });
    }

    function play(item) {
        post('api/play', { id: item.id, item: JSON.stringify(item) }).then(function () {
            setStatus(label('playStarted'));
        }).catch(function (error) {
            setStatus(label('error') + ': ' + error.message, true);
        });
    }

    function init() {
        dom.status = byId('status');
        dom.listView = byId('list-view');
        dom.detailsView = byId('details-view');
        dom.searchPanel = byId('search-panel');
        dom.searchInput = byId('search-input');
        dom.searchButton = byId('search-button');
        dom.searchHistory = byId('search-history');
        dom.searchHistoryLabel = byId('search-history-label');
        dom.searchHistoryChips = byId('search-history-chips');
        dom.chips = byId('category-chips');
        dom.sortPanel = byId('sort-panel');
        dom.sortLabel = byId('sort-label');
        dom.sortSelect = byId('sort-select');
        dom.items = byId('items');
        dom.loadMore = byId('load-more');
        dom.tabs = byId('tabs');
        dom.backButton = byId('back-button');
        dom.title = byId('title');
        dom.menuButton = byId('menu-button');
        dom.sectionMenu = byId('section-menu');
        dom.sectionMenuPanel = byId('section-menu-panel');

        request('api/config').then(function (data) {
            config = data;
            dom.title.textContent = label('catalog');
            dom.searchInput.placeholder = label('searchHint');
            dom.searchButton.textContent = label('searchAction');
            dom.searchHistoryLabel.textContent = label('searchHistory');
            dom.loadMore.textContent = label('loadMore');
            dom.sortLabel.textContent = label('sortTitle', '');
            dom.menuButton.setAttribute('aria-label', label('sections'));
            renderSort();
            renderChips();
            renderTabs();
            if (location.hash && location.hash.length > 1) {
                applyRoute();
            } else {
                categoryId = firstCategoryId();
                selectTab('catalog', false);
                var hash = routeHash();
                history.replaceState(null, '', hash);
                lastRoute = hash;
            }
        }).catch(function (error) {
            setStatus(label('noNetwork') + ': ' + error.message, true);
        });

        dom.menuButton.addEventListener('click', function () {
            renderSectionMenu();
            dom.sectionMenu.hidden = false;
        });
        dom.sectionMenu.addEventListener('click', function (event) {
            if (event.target === dom.sectionMenu) {
                dom.sectionMenu.hidden = true;
            }
        });

        Array.prototype.forEach.call(dom.tabs.querySelectorAll('button'), function (button) {
            button.addEventListener('click', function () {
                selectTab(button.getAttribute('data-tab'));
            });
        });
        dom.searchButton.addEventListener('click', function () {
            reload();
            pushRoute();
        });
        dom.searchInput.addEventListener('keydown', function (event) {
            if (event.key === 'Enter') {
                reload();
                pushRoute();
            }
        });
        dom.sortSelect.addEventListener('change', function () {
            sort = parseInt(dom.sortSelect.value, 10) || 0;
            reload();
            pushRoute();
        });
        dom.loadMore.addEventListener('click', function () {
            if (loading) {
                return;
            }
            page += 1;
            load(true);
        });
        dom.backButton.addEventListener('click', function () {
            if (history.length > 1) {
                history.back();
            } else {
                currentItem = null;
                dom.detailsView.hidden = true;
                dom.listView.hidden = false;
                dom.backButton.hidden = true;
                dom.title.textContent = label(tab);
            }
        });
        window.addEventListener('hashchange', applyRoute);
    }

    init();
}());
