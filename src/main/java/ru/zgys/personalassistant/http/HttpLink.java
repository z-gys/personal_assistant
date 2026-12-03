package ru.zgys.personalassistant.http;

import java.net.IDN;
import java.net.URI;
import java.util.Locale;

public final class HttpLink {
    private HttpLink() {}

    public static URI normalize(String url) {
        URI uri = URI.create(url.strip());
        String scheme = uri.getScheme();
        String authority = uri.getRawAuthority();
        if ((!"https".equalsIgnoreCase(scheme) && !"http".equalsIgnoreCase(scheme))
                || authority == null || authority.indexOf('@') >= 0) {
            throw invalid();
        }
        if (uri.getHost() == null && authority.chars().anyMatch(value -> value > 127)) {
            int port = authority.indexOf(':');
            String host = port < 0 ? authority : authority.substring(0, port);
            authority = IDN.toASCII(host, IDN.USE_STD3_ASCII_RULES) + (port < 0 ? "" : authority.substring(port));
        }
        URI normalized = URI.create(scheme.toLowerCase(Locale.ROOT) + "://" + authority.toLowerCase(Locale.ROOT)
                + uri.getRawPath() + (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery())
                + (uri.getRawFragment() == null ? "" : "#" + uri.getRawFragment()));
        if (normalized.getHost() == null || normalized.getPort() > 65535) {
            throw invalid();
        }
        return normalized;
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Ожидается HTTP(S)-адрес с именем узла без учётных данных.");
    }
}
