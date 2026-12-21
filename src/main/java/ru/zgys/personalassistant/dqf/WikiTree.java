package ru.zgys.personalassistant.dqf;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

final class WikiTree {
    private static final String PAGES = "https://api.wiki.yandex.net/v1/pages";
    private final RestClient client;
    private final URI root;

    WikiTree(RestClient.Builder builder, String rootUrl, String organization, String token) {
        root = URI.create(rootUrl.strip());
        if (!"https".equalsIgnoreCase(root.getScheme()) || root.getHost() == null || root.getUserInfo() != null
                || root.getPath().length() < 2) {
            throw new IllegalArgumentException("Задайте WIKI_ROOT_URL со ссылкой HTTPS на корень DQF.");
        }
        client = builder.defaultHeader("X-Org-Id", organization)
                .defaultHeader(HttpHeaders.AUTHORIZATION, "OAuth " + token).build();
    }

    record Page(long id, long revision, String relativeSlug, String url, String title, String content) {}

    private record Key(long id, String slug) {}

    List<Page> read() throws IOException {
        String requested = slug(root.getPath().substring(1));
        var first = key(get("?slug={slug}&raise_on_redirect=true", requested));
        if (!first.slug().equals(requested)) {
            throw new IOException("Путь корня Вики изменился.");
        }
        var result = new ArrayList<Page>();
        for (var entry : descendants(first).entrySet()) {
            var key = new Key(entry.getKey(), entry.getValue());
            var page = get("/" + key.id() + "?fields=content,last_revision_id&raise_on_redirect=true");
            if (!key(page).equals(key) || !page.path("content").isTextual()) {
                throw new IOException("Данные страницы Вики расходятся с обходом или отсутствует содержимое.");
            }
            String relative = key.equals(first) ? requested.substring(requested.lastIndexOf('/') + 1)
                    : key.slug().substring(requested.length() + 1);
            result.add(new Page(key.id(), number(page.path("last_revision_id")), relative, original(key.slug()),
                    page.path("title").asText(""), page.get("content").textValue()));
        }
        return result;
    }

    private Map<Long, String> descendants(Key first) throws IOException {
        String path = "/" + first.id() + "/descendants?include_self=true&page_size=100";
        var cursors = new HashSet<String>();
        var pages = new LinkedHashMap<Long, String>();
        var slugs = new HashSet<String>();
        String cursor = null;
        do {
            var batch = cursor == null ? get(path) : get(path + "&cursor={cursor}", cursor);
            if (!batch.path("results").isArray() || !batch.has("next_cursor")) {
                throw new IOException("Неполная выдача дерева Вики.");
            }
            for (var item : batch.get("results")) {
                var page = key(item);
                if ((!page.equals(first) && !page.slug().startsWith(first.slug() + "/"))
                        || pages.putIfAbsent(page.id(), page.slug()) != null || !slugs.add(page.slug())) {
                    throw new IOException("Повтор страницы или выход за пределы DQF.");
                }
            }
            var next = batch.get("next_cursor");
            cursor = next.textValue();
            if (!next.isNull() && (cursor == null || cursor.isBlank() || !cursors.add(cursor))) {
                throw new IOException("Неверный или повторный курсор Вики.");
            }
        } while (cursor != null);
        if (!first.slug().equals(pages.get(first.id()))) {
            throw new IOException("В дереве Вики отсутствует корневая страница.");
        }
        return pages;
    }

    private JsonNode get(String path, Object... variables) throws IOException {
        try {
            var response = client.get().uri(PAGES + path, variables).accept(MediaType.APPLICATION_JSON)
                    .retrieve().toEntity(JsonNode.class);
            if (response.getStatusCode().value() != 200 || response.getBody() == null) {
                throw new IOException("Неожиданный ответ Вики.");
            }
            return response.getBody();
        } catch (RestClientException ex) {
            // HTTP exceptions can include a private response body.
            throw new IOException("Не удалось прочитать Вики (" + ex.getClass().getSimpleName() + ").");
        }
    }

    private static Key key(JsonNode page) throws IOException {
        return new Key(number(page.path("id")), slug(page.path("slug").textValue()));
    }

    private static long number(JsonNode node) throws IOException {
        if (!node.isIntegralNumber() || !node.canConvertToLong() || node.longValue() < 1) {
            throw new IOException("Вики не вернула числовой ID или версию страницы.");
        }
        return node.longValue();
    }

    private static String slug(String value) throws IOException {
        if (value == null || value.isBlank()) {
            throw new IOException("Не получен путь страницы Вики.");
        }
        String slug = value.endsWith("/") ? value.substring(0, value.length() - 1) : value;
        for (String part : slug.split("/", -1)) {
            if (part.isBlank() || part.equals(".") || part.equals("..") || part.contains("\\")
                    || part.codePoints().anyMatch(Character::isISOControl)) {
                throw new IOException("Некорректный путь страницы Вики.");
            }
        }
        return slug;
    }

    private String original(String slug) throws IOException {
        try {
            return new URI("https", root.getRawAuthority(), "/" + slug + "/", null, null).toASCIIString();
        } catch (URISyntaxException ex) {
            throw new IOException("Не удалось составить ссылку на оригинал страницы.");
        }
    }
}
