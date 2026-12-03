package ru.zgys.personalassistant.websearch;

import static java.util.concurrent.TimeUnit.SECONDS;

import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

public final class TavilySearch {
    private static final int MAX_RESULTS = 3;

    private final RestClient client;
    private final ObjectReader json;
    private final LongSupplier nanoTime;
    private final AtomicReference<Backoff> backoff = new AtomicReference<>();

    public TavilySearch(RestClient client, ObjectMapper mapper, LongSupplier nanoTime) {
        this.client = client;
        this.json = mapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
        this.nanoTime = nanoTime;
    }

    public List<Result> search(String question) {
        Backoff current = backoff.get();
        if (current != null && current.remainingAt(nanoTime.getAsLong()) > 0) {
            throw new Failure(Reason.RATE_LIMIT);
        }
        if (Thread.currentThread().isInterrupted()) {
            throw new Failure(Reason.UNAVAILABLE);
        }

        try {
            var response = client.post().uri("/search")
                    .contentType(MediaType.APPLICATION_JSON)
                    .header("X-Tavily-Access-Mode", "keyless")
                    .body(Map.of("query", question, "search_depth", "basic", "auto_parameters", false,
                            "max_results", MAX_RESULTS, "include_answer", false))
                    .retrieve().toEntity(byte[].class);
            byte[] body = response.getBody();
            if (response.getStatusCode().value() != 200 || body == null || body.length == 0) {
                throw new Failure(Reason.UNAVAILABLE);
            }
            return results(json.readTree(body));
        } catch (RestClientResponseException ex) {
            if (ex.getStatusCode().value() == 429) {
                rememberBackoff(ex.getResponseHeaders());
                throw new Failure(Reason.RATE_LIMIT);
            }
            throw new Failure(Reason.UNAVAILABLE);
        } catch (RestClientException | IOException ex) {
            throw new Failure(Reason.UNAVAILABLE);
        }
    }

    private void rememberBackoff(HttpHeaders headers) {
        String header = headers == null ? null : headers.getFirst(HttpHeaders.RETRY_AFTER);
        if (header == null || !header.strip().matches("[0-9]+")) {
            return;
        }
        long seconds;
        try {
            seconds = Long.parseLong(header.strip());
        } catch (NumberFormatException ex) {
            return;
        }
        if (seconds > 0) {
            var candidate = new Backoff(nanoTime.getAsLong(), SECONDS.toNanos(seconds));
            backoff.accumulateAndGet(candidate, (old, next) -> {
                long now = nanoTime.getAsLong();
                return old == null || next.remainingAt(now) > old.remainingAt(now) ? next : old;
            });
        }
    }

    private static List<Result> results(JsonNode response) {
        JsonNode rows = response == null ? null : response.get("results");
        if (rows == null || !rows.isArray()) {
            throw new Failure(Reason.UNAVAILABLE);
        }
        List<Result> results = new ArrayList<>();
        for (JsonNode row : rows) {
            String title = row.path("title").textValue();
            String excerpt = row.path("content").textValue();
            URI url = webUrl(row.path("url").textValue());
            if (title != null && !title.isBlank() && excerpt != null && !excerpt.isBlank() && url != null) {
                results.add(new Result(title, excerpt, url));
                if (results.size() == MAX_RESULTS) {
                    break;
                }
            }
        }
        if (results.isEmpty() && !rows.isEmpty()) {
            throw new Failure(Reason.UNAVAILABLE);
        }
        return List.copyOf(results);
    }

    private static URI webUrl(String value) {
        if (value != null) {
            try {
                URI url = URI.create(value);
                if (url.getHost() != null && url.getUserInfo() == null
                        && ("https".equalsIgnoreCase(url.getScheme()) || "http".equalsIgnoreCase(url.getScheme()))) {
                    return url;
                }
            } catch (IllegalArgumentException ex) {
                // Некорректный адрес не годится для ссылки на источник.
            }
        }
        return null;
    }

    private record Backoff(long startedAt, long duration) {
        long remainingAt(long now) {
            return duration - (now - startedAt);
        }
    }

    public record Result(String title, String content, URI url) {}

    public enum Reason { RATE_LIMIT, UNAVAILABLE }

    public static final class Failure extends RuntimeException {
        private final Reason reason;

        private Failure(Reason reason) {
            super(reason == Reason.RATE_LIMIT ? "Лимит Tavily исчерпан." : "Веб-поиск недоступен.");
            this.reason = reason;
        }

        public Reason reason() {
            return reason;
        }
    }
}
