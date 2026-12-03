package ru.zgys.personalassistant.links;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Comparator;
import java.util.Optional;
import java.util.regex.Pattern;

import org.apache.hc.client5.http.utils.URIUtils;
import org.jsoup.Jsoup;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import ru.zgys.personalassistant.http.HttpLink;

final class LinkSource {
    private static final int MAX_BYTES = 512 * 1024;
    private static final int MAX_EVIDENCE = 12_000;
    private static final int MAX_REDIRECTS = 5;
    private static final String GITHUB_API = "api.github.com";
    private static final MediaType README = MediaType.parseMediaType("application/vnd.github.raw+json");
    private static final MediaType MARKDOWN = MediaType.parseMediaType("text/markdown");
    private static final Pattern REPOSITORY_PATH = Pattern.compile("/([A-Za-z0-9-]+/[A-Za-z0-9_.-]+)/?");
    private static final Page EMPTY = new Page(null, null);

    private final RestClient client;

    LinkSource(RestClient client) {
        this.client = client;
    }

    Optional<String> readTool(URI url) {
        URI readme = readmeUrl(url);
        return read(readme == null ? withoutFragment(url) : readme, readme == null ? Kind.TOOL : Kind.README);
    }

    Optional<String> readArticle(URI url) {
        return read(withoutFragment(url), Kind.ARTICLE);
    }

    private Optional<String> read(URI target, Kind kind) {
        try {
            for (int redirects = 0; redirects <= MAX_REDIRECTS; redirects++) {
                Page page = fetch(target, kind);
                if (page.location() == null) {
                    return Optional.ofNullable(page.text());
                }
                URI next = withoutFragment(HttpLink.normalize(URIUtils.resolve(target, page.location()).toString()));
                if (("https".equals(target.getScheme()) && !"https".equals(next.getScheme()))
                        || (kind == Kind.README && !GITHUB_API.equals(next.getHost()))) {
                    return Optional.empty();
                }
                target = next;
            }
        } catch (RestClientException | IllegalArgumentException ex) {
            return Optional.empty();
        }
        return Optional.empty();
    }

    private Page fetch(URI target, Kind kind) {
        var request = client.get().uri(target);
        if (kind == Kind.README) {
            request.accept(README);
        }
        return request.exchange((sent, response) -> {
            int status = response.getStatusCode().value();
            if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                return new Page(response.getHeaders().getLocation(), null);
            }
            if (status != 200) {
                return EMPTY;
            }
            MediaType type = response.getHeaders().getContentType();
            boolean plainText = type != null && (MediaType.TEXT_PLAIN.includes(type) || MARKDOWN.includes(type)
                    || (kind == Kind.README && README.includes(type)));
            if (!plainText && (kind == Kind.README || (type != null && !MediaType.TEXT_HTML.includes(type)
                    && !MediaType.APPLICATION_XHTML_XML.includes(type)))) {
                return EMPTY;
            }
            String text = extractText(response.getBody().readNBytes(MAX_BYTES), type, plainText, kind).strip();
            if (text.isEmpty()) {
                return EMPTY;
            }
            int length = Math.min(MAX_EVIDENCE, text.codePointCount(0, text.length()));
            return new Page(null, text.substring(0, text.offsetByCodePoints(0, length)));
        });
    }

    private static URI withoutFragment(URI uri) {
        String ascii = uri.toASCIIString();
        int fragment = ascii.indexOf('#');
        return URI.create(fragment < 0 ? ascii : ascii.substring(0, fragment));
    }

    private static URI readmeUrl(URI url) {
        if (!"github.com".equals(url.getHost()) && !"www.github.com".equals(url.getHost())) {
            return null;
        }
        var path = REPOSITORY_PATH.matcher(url.getPath());
        if (!path.matches()) {
            return null;
        }
        String repository = path.group(1).replaceFirst("\\.git$", "");
        return URI.create("https://" + GITHUB_API + "/repos/" + repository + "/readme");
    }

    private static String extractText(byte[] bytes, MediaType type, boolean plainText, Kind kind) throws IOException {
        var charset = type == null ? null : type.getCharset();
        if (plainText) {
            return new String(bytes, charset == null ? StandardCharsets.UTF_8 : charset);
        }
        var html = Jsoup.parse(new ByteArrayInputStream(bytes), charset == null ? null : charset.name(), "");
        html.select("script, style, nav, footer, [hidden]").remove();
        if (kind == Kind.ARTICLE) {
            html.select("aside, form, noscript, template").remove();
            var main = html.selectFirst("main, [role=main]");
            var content = main == null ? html.body() : main;
            String text = content.select("article").stream().map(element -> element.text())
                    .max(Comparator.comparingInt(String::length)).orElseGet(content::text);
            return text.isBlank() ? "" : html.title() + "\n" + text;
        }
        String description = html.select("meta[name=description], meta[property=og:description]").attr("content");
        String body = html.body().text();
        return description.isBlank() && body.isBlank() ? "" : String.join("\n", html.title(), description, body);
    }

    private enum Kind { TOOL, README, ARTICLE }

    private record Page(URI location, String text) {}
}
