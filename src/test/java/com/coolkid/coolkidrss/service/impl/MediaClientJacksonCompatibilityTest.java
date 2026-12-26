package com.coolkid.coolkidrss.service.impl;

import com.coolkid.coolkidrss.config.JacksonConfig;
import com.coolkid.coolkidrss.model.tmdb.TmdbMediaInfo;
import com.coolkid.coolkidrss.util.RedisUtil;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Local HTTP fixtures exercise both external JSON contracts without real API credentials. */
class MediaClientJacksonCompatibilityTest {
    private final JsonMapper mapper = JsonMapper.builder()
            .addModule(new JacksonConfig().longAsStringModule()).build();
    private HttpServer server;
    private String baseUrl;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void anitopyRequestAndExtractedResponsePreserveValues() {
        AtomicReference<JsonNode> request = new AtomicReference<>();
        server.createContext("/v1/parse", exchange -> {
            request.set(mapper.readTree(exchange.getRequestBody().readAllBytes()));
            respond(exchange, 200, """
                    {"result":{"extracted":{"title":"测试动画","year":2026,"episode":[1,2],"resolution":"1080p"}}}
                    """);
        });

        var service = new AnitopyMlServiceImpl(mapper, baseUrl, 2, 5);
        Map<String, Object> result = service.parse("[Test] 测试动画 01-02").orElseThrow();

        assertEquals("[Test] 测试动画 01-02", request.get().path("title").asText());
        assertEquals("测试动画", result.get("title"));
        assertEquals(2026, ((Number) result.get("year")).intValue());
        assertEquals(List.of(1, 2), result.get("episode"));
        assertEquals("1080p", result.get("resolution"));
    }

    @Test
    void anitopyMissingExtractedOrFailedResponseIsEmpty() {
        server.createContext("/v1/parse", exchange -> {
            JsonNode request = mapper.readTree(exchange.getRequestBody().readAllBytes());
            if (request.path("title").asText().equals("http error")) {
                respond(exchange, 503, "{}");
            } else {
                respond(exchange, 200, """
                        {"result":{"extracted":null}}
                        """);
            }
        });
        var service = new AnitopyMlServiceImpl(mapper, baseUrl, 2, 5);
        assertTrue(service.parse("missing").isEmpty());
        assertTrue(service.parse("http error").isEmpty());
    }

    @SuppressWarnings("unchecked")
    @Test
    void tmdbSearchDetailsAndCachePreserveMediaInformation() {
        AtomicReference<String> searchQuery = new AtomicReference<>();
        AtomicReference<String> sentToken = new AtomicReference<>();
        server.createContext("/search/multi", exchange -> {
            searchQuery.set(exchange.getRequestURI().getQuery());
            sentToken.set(exchange.getRequestHeaders().getFirst("Authorization"));
            respond(exchange, 200, """
                    {"results":[
                        {"id":11,"media_type":"person","name":"测试电影"},
                        {"id":12,"media_type":"movie","title":"测试电影","release_date":"2025-01-01"},
                        {"id":42,"media_type":"movie","title":"测试电影","release_date":"2026-01-01"}
                    ]}
                    """);
        });
        server.createContext("/movie/42", exchange -> respond(exchange, 200, """
                {"id":42,"title":"测试电影","original_title":"Test Movie","release_date":"2026-01-01",
                 "poster_path":"/poster.jpg","backdrop_path":null,"overview":"简介","original_language":"zh",
                 "vote_average":8.5,"vote_count":20,"genres":[{"name":"动画"}],"runtime":90,"status":"Released"}
                """));

        RedisUtil<TmdbMediaInfo> redis = mock(RedisUtil.class);
        when(redis.get(anyString())).thenReturn(Mono.empty());
        when(redis.set(anyString(), any(TmdbMediaInfo.class), any(Duration.class)))
                .thenReturn(Mono.just(true));

        var service = new TmdbServiceImpl(mapper, redis);
        ReflectionTestUtils.setField(service, "apiToken", "fixture-token");
        ReflectionTestUtils.setField(service, "baseUrl", baseUrl);
        ReflectionTestUtils.setField(service, "language", "zh-CN");
        ReflectionTestUtils.setField(service, "imageBaseUrl", "http://example.test/img");

        TmdbMediaInfo result = service.findByName("测试电影", 2026).orElseThrow();
        assertTrue(searchQuery.get().contains("query=测试电影"));
        assertEquals("Bearer fixture-token", sentToken.get());
        assertEquals(42L, result.id());
        assertEquals("movie", result.mediaType());
        assertEquals("测试电影", result.name());
        assertEquals(2026, result.releaseYear());
        assertEquals("http://example.test/img/poster.jpg", result.posterUrl());
        assertNull(result.backdropUrl());
        assertEquals(List.of("动画"), result.genres());
        assertEquals(90, result.runtimeMinutes());
        assertEquals(8.5, result.voteAverage());
        verify(redis).set(anyString(), eq(result), any(Duration.class));

        // Boot 4's Jackson 3 mapper must retain the user-facing Long-as-string contract.
        JsonNode json = mapper.readTree(mapper.writeValueAsString(result.toMap()));
        assertTrue(json.path("id").isString());
        assertEquals("42", json.path("id").asText());
    }

    private static void respond(HttpExchange exchange, int code, String json) throws IOException {
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=UTF-8");
        exchange.sendResponseHeaders(code, body.length);
        try (var output = exchange.getResponseBody()) {
            output.write(body);
        } finally {
            exchange.close();
        }
    }
}
