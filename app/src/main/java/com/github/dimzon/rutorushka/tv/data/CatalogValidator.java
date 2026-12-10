package com.github.dimzon.rutorushka.tv.data;

/** Decides whether a response body is the Rutor catalog rather than a stub page. */
public interface CatalogValidator {
    boolean isCatalog(String body, String url);
}
