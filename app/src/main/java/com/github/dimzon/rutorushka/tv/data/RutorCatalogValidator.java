package com.github.dimzon.rutorushka.tv.data;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;

import java.util.List;
import java.util.Locale;

/** Production catalog validation shared by the probe and proxy paths. */
final class RutorCatalogValidator implements CatalogValidator {
    private final List<String> markers;

    RutorCatalogValidator(List<String> markers) {
        this.markers = markers;
    }

    @Override
    public boolean isCatalog(String body, String url) {
        if (body == null || body.isEmpty()) {
            return false;
        }
        Document document = Jsoup.parse(body, url);
        if (RutorParser.isRutorCatalogDocument(document)) {
            return true;
        }
        String content = document.outerHtml().toLowerCase(Locale.ROOT);
        for (String marker : markers) {
            if (!content.contains(marker.toLowerCase(Locale.ROOT))) {
                return false;
            }
        }
        return true;
    }
}
