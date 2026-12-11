package com.github.dimzon.rutorushka.tv.data;

import java.security.KeyStore;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

/**
 * Trust manager with two explicit modes:
 *
 * - a certificate issued to ANY mirror host from the whitelist is accepted with
 *   the full platform CA/validity check. The binding to the requested hostname
 *   is intentionally widened: the mirror answers with a rutor.info certificate
 *   even when 6tor.org is requested. This is required by the shared-pool TLS
 *   probe in MirrorProber, which uses an http-only mirror name as the SNI
 *   against a sibling mirror's address. Do not turn this into strict hostname
 *   matching: that silently breaks automatic discovery on filtered networks.
 * - certificates for other hosts (images, CDNs) are trusted as configured, so
 *   a broken third-party certificate cannot block the catalog.
 */
final class MirrorTrustManager implements X509TrustManager {

    private final X509TrustManager delegate;
    private final List<String> whitelist;
    private final boolean trustNonMirror;

    MirrorTrustManager(List<String> whitelist, boolean trustNonMirror) {
        this.delegate = platformManager();
        this.whitelist = whitelist == null ? Collections.<String>emptyList() : whitelist;
        this.trustNonMirror = trustNonMirror;
    }

    boolean isMirrorHost(String hostname) {
        if (hostname == null) {
            return false;
        }
        String normalized = hostname.toLowerCase(Locale.US);
        for (String allowed : whitelist) {
            if (normalized.equals(allowed.toLowerCase(Locale.US))
                    || normalized.endsWith("." + allowed.toLowerCase(Locale.US))) {
                return true;
            }
        }
        return false;
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType)
            throws CertificateException {
        delegate.checkClientTrusted(chain, authType);
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType)
            throws CertificateException {
        if (chain == null || chain.length == 0) {
            throw new CertificateException("Empty certificate chain");
        }
        if (hasMirrorName(chain[0])) {
            delegate.checkServerTrusted(chain, authType);
            return;
        }
        if (trustNonMirror) {
            return;
        }
        delegate.checkServerTrusted(chain, authType);
    }

    @Override
    public X509Certificate[] getAcceptedIssuers() {
        return delegate.getAcceptedIssuers();
    }

    private boolean hasMirrorName(X509Certificate certificate) {
        Collection<List<?>> names;
        try {
            names = certificate.getSubjectAlternativeNames();
        } catch (Exception ignored) {
            names = null;
        }
        String subject = String.valueOf(certificate.getSubjectDN());
        for (String allowed : whitelist) {
            if (containsName(subject, allowed)) {
                return true;
            }
            if (names != null) {
                for (List<?> entry : names) {
                    if (entry != null && entry.size() > 1
                            && entry.get(0) instanceof Integer
                            && (Integer) entry.get(0) == 2
                            && containsName(String.valueOf(entry.get(1)), allowed)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static boolean containsName(String text, String allowed) {
        return text.toLowerCase(Locale.US).contains(allowed.toLowerCase(Locale.US));
    }

    static X509TrustManager platformManager() {
        try {
            TrustManagerFactory factory = TrustManagerFactory.getInstance(
                    TrustManagerFactory.getDefaultAlgorithm());
            factory.init((KeyStore) null);
            for (TrustManager manager : factory.getTrustManagers()) {
                if (manager instanceof X509TrustManager) {
                    return (X509TrustManager) manager;
                }
            }
        } catch (Exception ignored) {
            // Fall through to a manager that rejects everything.
        }
        return new X509TrustManager() {
            @Override
            public void checkClientTrusted(X509Certificate[] chain, String authType)
                    throws CertificateException {
                throw new CertificateException("No platform trust manager");
            }

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String authType)
                    throws CertificateException {
                throw new CertificateException("No platform trust manager");
            }

            @Override
            public X509Certificate[] getAcceptedIssuers() {
                return new X509Certificate[0];
            }
        };
    }
}
