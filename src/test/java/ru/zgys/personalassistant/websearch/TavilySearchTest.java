package ru.zgys.personalassistant.websearch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.headerDoesNotExist;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.net.URI;
import java.util.concurrent.atomic.AtomicLong;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.client.ResponseActions;
import org.springframework.web.client.RestClient;

class TavilySearchTest {
    private final AtomicLong nanoTime = new AtomicLong();
    private MockRestServiceServer server;
    private TavilySearch search;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder().baseUrl("https://api.tavily.com");
        server = MockRestServiceServer.bindTo(builder).build();
        search = new TavilySearch(builder.build(), new ObjectMapper(), nanoTime::get);
    }

    @Test
    void sendsOnlyTheOriginalQuestionAndReturnsTheTitleExcerptAndUrl() {
        expectSearch().andExpect(content().json("""
                {"query":"Как работает SQLite WAL?\\nЧто означает «checkpoint»?!","search_depth":"basic",
                 "auto_parameters":false,"max_results":3,"include_answer":false}
                """, JsonCompareMode.STRICT)).andRespond(withSuccess("""
                {"answer":"Не использовать готовый ответ провайдера", "results":[
                   {"title":"Недопустимый адрес","content":"Фрагмент.","url":"file:///tmp/result"},
                   {"title":"SQLite WAL","content":"Checkpoint переносит записи из WAL в файл базы.",
                    "url":"https://sqlite.example.test/wal#checkpoint","score":0.92}
                ]}
                """, MediaType.APPLICATION_JSON));

        assertThat(search.search("Как работает SQLite WAL?\nЧто означает «checkpoint»?!")).containsExactly(
                new TavilySearch.Result("SQLite WAL", "Checkpoint переносит записи из WAL в файл базы.",
                        URI.create("https://sqlite.example.test/wal#checkpoint")));
        server.verify();
    }

    @ParameterizedTest
    @ValueSource(strings = {" ", "null", "{}", "{\"results\":{}}", "{\"results\":[]}{}",
            "{\"results\":[{\"title\":\"Материал\",\"content\":\"Фрагмент\",\"url\":\"/relative\"}]}"})
    void treatsDamagedResultsAsProviderUnavailability(String body) {
        expectSearch().andRespond(withSuccess(body, MediaType.APPLICATION_JSON));

        assertThatThrownBy(() -> search.search("Как работает SQLite WAL?"))
                .isInstanceOfSatisfying(TavilySearch.Failure.class,
                        failure -> assertThat(failure.reason()).isEqualTo(TavilySearch.Reason.UNAVAILABLE));
        server.verify();
    }

    private ResponseActions expectSearch() {
        return server.expect(requestTo("https://api.tavily.com/search"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(header("X-Tavily-Access-Mode", "keyless"))
                .andExpect(headerDoesNotExist(HttpHeaders.AUTHORIZATION));
    }
}
