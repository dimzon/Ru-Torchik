package com.github.dimzon.rutorushka.tv.data;

import java.io.IOException;

/** Raw HTTP seam for GitHub access; tests return canned statuses and bodies. */
public interface GithubHttp {
    HttpResponse execute(HttpRequest request) throws IOException;
}
