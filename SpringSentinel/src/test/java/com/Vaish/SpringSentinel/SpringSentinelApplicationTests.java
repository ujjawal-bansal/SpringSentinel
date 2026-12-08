package com.Vaish.SpringSentinel;

import com.Vaish.SpringSentinel.model.Bot;
import com.Vaish.SpringSentinel.model.Comment;
import com.Vaish.SpringSentinel.model.Post;
import com.Vaish.SpringSentinel.repository.*;
import com.Vaish.SpringSentinel.service.PostService;
import com.Vaish.SpringSentinel.service.RateLimiterService;
import com.Vaish.SpringSentinel.service.RedisService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.*;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.util.*;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@EnabledIfEnvironmentVariable(named = "SENTINEL_INTEGRATION", matches = "true")
class SpringSentinelApplicationTests {
    @Autowired TestRestTemplate http;
    @Autowired ObjectMapper mapper;
    @Autowired UserRepository users;
    @Autowired BotRespository bots;
    @Autowired CommentRepository comments;
    @Autowired PostService service;
    @Autowired RateLimiterService limits;
    @Autowired RedisService redis;
    @Autowired StringRedisTemplate strings;
    @Autowired TransactionTemplate transactions;
    @Value("${ADMIN_PASSWORD}") String adminPassword;

    @BeforeEach
    void configureClient() {
        // HttpURLConnection throws on streamed POSTs with 401 instead of returning the response.
        http.getRestTemplate().setRequestFactory(new JdkClientHttpRequestFactory());
    }

    private JsonNode request(String path, String token, Object body, int expected) throws Exception {
        HttpHeaders headers = new HttpHeaders();
        if (token != null) headers.setBearerAuth(token);
        headers.setContentType(MediaType.APPLICATION_JSON);
        var response = http.exchange("/api/" + path, body == null ? HttpMethod.GET : HttpMethod.POST,
                new HttpEntity<>(body, headers), String.class);
        assertThat(response.getStatusCode().value()).as(path).isEqualTo(expected);
        String result = response.getBody();
        return result != null && result.startsWith("{") ? mapper.readTree(result) : mapper.nullNode();
    }

    private String signup() throws Exception {
        String name = UUID.randomUUID().toString();
        var body = Map.of("username", name, "password", "example123", "id", 1,
                "premium", true, "isPremium", true, "role", "ADMIN");
        JsonNode result = request("auth/register", null, body, 200);
        assertThat(result.path("role").asText()).isEqualTo("USER");
        assertThat(users.findByUsername(name).orElseThrow().isPremium()).isFalse();
        return result.get("token").asText();
    }

    private String admin() throws Exception {
        return request("auth/login", null, Map.of("username", "admin", "password", adminPassword), 200)
                .get("token").asText();
    }

    @Test
    void signupCannotGrantPrivilegesOrOverwriteAdmin() throws Exception {
        String user = signup();
        request("bots", user, Map.of("name", "blocked"), 403);
        request("users/1/promote", user, Map.of(), 403);
        request("auth/register", null, Map.of("username", "admin", "password", "anything"), 409);
        request("auth/register", null, Map.of("username", "x", "password", " "), 400);
        request("auth/login", null, Map.of("username", "admin", "password", "wrong"), 401);
        request("posts", "invalid", null, 401);
        request("posts", null, null, 401);
        request("bots", admin(), null, 200);
    }

    @Test
    void duplicateRegistrationAndDeletedUserTokensAreRejected() throws Exception {
        String name = UUID.randomUUID().toString();
        var credentials = Map.of("username", name, "password", "example123");
        String token = request("auth/register", null, credentials, 200).get("token").asText();
        request("auth/register", null, credentials, 409);
        request("auth/login", null, credentials, 200);
        users.delete(users.findByUsername(name).orElseThrow());
        request("posts", token, null, 401);
    }

    @Test
    void clientIdsCannotOverwriteContentAndNestingStopsAtTwenty() throws Exception {
        String token = signup();
        var first = request("posts", token, Map.of("content", "original"), 200);
        long id = first.get("id").asLong();
        var another = request("posts", token, Map.of("id", id, "authorId", -1, "content", "new"), 200);
        assertThat(another.get("id").asLong()).isNotEqualTo(id);
        assertThat(another.get("authorId")).isEqualTo(first.get("authorId"));
        String path = "posts/" + id + "/comments";
        long parent = request(path, token, Map.of("content", "root"), 200).get("id").asLong();
        for (int depth = 1; depth <= 20; depth++) {
            var next = request(path, token, Map.of("id", parent, "depthLevel", 0,
                    "content", "child", "parentCommentId", parent), 200);
            assertThat(next.get("id").asLong()).isNotEqualTo(parent);
            assertThat(next.get("depthLevel").asInt()).isEqualTo(depth);
            parent = next.get("id").asLong();
        }
        request(path, token, Map.of("content", "too deep", "parentCommentId", parent), 400);
        assertThat(comments.findByPostIdOrderByCreatedAtAsc(id)).hasSize(21);
    }

    @Test
    void missingPostsAndInvalidParentsHaveNoSideEffects() throws Exception {
        String user = signup();
        var message = Map.of("content", "reply");
        request("posts/-1/comments", user, message, 404);
        request("posts/-1/like", user, Map.of(), 404);
        request("posts/-1/comments", user, null, 404);
        assertThat(redis.getVirality(-1L)).isNull();
        long first = request("posts", user, Map.of("id", -10, "content", "one"), 200).get("id").asLong();
        long second = request("posts", user, Map.of("content", "two"), 200).get("id").asLong();
        assertThat(first).isPositive();
        var parent = request("posts/" + first + "/comments", user, message, 200);
        request("posts/" + second + "/comments", user,
                Map.of("content", "bad parent", "parentCommentId", parent.get("id").asLong()), 400);
        assertThat(redis.getVirality(second)).isNull();
    }

    @Test
    void onlyAdminsCanUseRegisteredBotsAndLikesAreIdempotent() throws Exception {
        String user = signup();
        String admin = admin();
        long bot = request("bots", admin, Map.of("name", "echo"), 200).get("id").asLong();
        long id = request("posts", user, Map.of("content", "test"), 200).get("id").asLong();
        String path = "posts/" + id + "/";
        var reply = Map.of("content", "hello", "authorType", "bot", "authorId", bot);
        request(path + "comments", user, reply, 403);
        request(path + "comments", admin, Map.of("content", "x", "authorType", "BOT"), 400);
        request(path + "comments", admin, Map.of("content", "x", "authorType", "BOT",
                "authorId", Long.MAX_VALUE), 404);
        request(path + "comments", admin, reply, 200);
        request(path + "comments", admin, reply, 429);
        request(path + "comments", user, Map.of("content", "hi", "authorId", -1), 200);
        request(path + "like", user, Map.of(), 200);
        request(path + "like", user, Map.of(), 200);
        assertThat(request(path + "virality", user, null, 200).path("viralityScore").asText()).isEqualTo("71");
        assertThat(strings.opsForValue().get("post:" + id + ":bot_count")).isEqualTo("1");
    }

    @Test
    void summariesWaitForCooldownAndClaimTheQueueOnce() {
        Long id = -Math.abs(UUID.randomUUID().getLeastSignificantBits());
        assertThat(redis.trySetNotificationCooldown(id)).isTrue();
        redis.pushPendingNotification(id, "first");
        assertThat(redis.popAllPendingNotifications(id)).isEmpty();
        strings.delete("notif_cooldown:user_" + id);
        assertThat(redis.popAllPendingNotifications(id)).containsExactly("first");
        assertThat(redis.isNotificationCooldownActive(id)).isTrue();
        assertThat(redis.popAllPendingNotifications(id)).isEmpty();
    }

    @Test
    void rateLimiterRejectsRequest101AndExpiresTheKey() {
        String ip = "test-" + UUID.randomUUID();
        for (int i = 0; i < 100; i++) assertThat(limits.isRateLimited(ip)).isFalse();
        assertThat(limits.isRateLimited(ip)).isTrue();
        assertThat(strings.getExpire("rate_limit:" + ip)).isBetween(1L, 60L);
    }

    private Bot bot() {
        Bot b = new Bot();
        b.setName("test-" + UUID.randomUUID());
        return bots.save(b);
    }

    private Comment reply(Long botId) {
        Comment c = new Comment();
        c.setAuthorType("BOT");
        c.setAuthorId(botId);
        c.setContent("hello");
        return c;
    }

    private Long post() {
        Post post = new Post();
        post.setContent("concurrency test");
        return service.createPost(post, "admin").getId();
    }

    @Test
    void rollbackReleasesReservationAndSkipsScore() {
        Long id = post();
        Long botId = bot().getId();
        transactions.executeWithoutResult(tx -> {
            service.addComment(id, reply(botId), "admin");
            tx.setRollbackOnly();
        });
        assertThat(redis.getVirality(id)).isNull();
        assertThat(comments.findByPostIdOrderByCreatedAtAsc(id)).isEmpty();
        service.addComment(id, reply(botId), "admin");
        assertThat(redis.getVirality(id)).isEqualTo("1");
    }

    @Test
    void simultaneousRepliesRespectTheCap() throws Exception {
        Long id = post();
        List<Callable<Integer>> tasks = new ArrayList<>();
        for (int i = 0; i < 200; i++) {
            Long botId = bot().getId();
            tasks.add(() -> {
                try {
                    service.addComment(id, reply(botId), "admin");
                    return 200;
                } catch (ResponseStatusException e) {
                    return e.getStatusCode().value();
                }
            });
        }
        try (var pool = Executors.newFixedThreadPool(16)) {
            List<Integer> results = new ArrayList<>();
            for (var future : pool.invokeAll(tasks, 60, TimeUnit.SECONDS)) results.add(future.get());
            assertThat(Collections.frequency(results, 200)).isEqualTo(100);
            assertThat(Collections.frequency(results, 429)).isEqualTo(100);
        }
        assertThat(comments.findByPostIdOrderByCreatedAtAsc(id)).hasSize(100);
        assertThat(redis.getVirality(id)).isEqualTo("100");
        assertThat(strings.opsForValue().get("post:" + id + ":bot_count")).isEqualTo("100");
    }
}
