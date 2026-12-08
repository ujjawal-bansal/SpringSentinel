package com.Vaish.SpringSentinel.service;

import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.util.Collections;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

@Service
@RequiredArgsConstructor
public class RedisService {

    private final StringRedisTemplate redisTemplate;

    // ── Cached Lua scripts ───────────────────────────────────────
    private static final DefaultRedisScript<Long> RESERVE = new DefaultRedisScript<>("""
            if tonumber(redis.call('GET', KEYS[1]) or '0') >= tonumber(ARGV[1]) then return 0 end
            if redis.call('EXISTS', KEYS[2]) == 1 then return -1 end
            redis.call('INCR', KEYS[1])
            redis.call('SET', KEYS[2], ARGV[2], 'EX', 600)
            return 1
            """, Long.class);

    private static final DefaultRedisScript<Long> RELEASE = new DefaultRedisScript<>("""
            if redis.call('GET', KEYS[2]) == ARGV[1] then redis.call('DEL', KEYS[2]) end
            if tonumber(redis.call('GET', KEYS[1]) or '0') > 0 then
                return redis.call('DECR', KEYS[1])
            end
            return 0
            """, Long.class);

    private static final DefaultRedisScript<Long> LIKE = new DefaultRedisScript<>("""
            if redis.call('SADD', KEYS[1], ARGV[1]) == 1 then
                return redis.call('INCRBY', KEYS[2], 20)
            end
            return 0
            """, Long.class);

    private static final DefaultRedisScript<List> POP_NOTIFS_SCRIPT;

    static {
        POP_NOTIFS_SCRIPT = new DefaultRedisScript<>();
        POP_NOTIFS_SCRIPT.setScriptText(
                "local messages = " +
                        "redis.call('LRANGE', KEYS[1], 0, -1) " +
                        "redis.call('DEL', KEYS[1]) " +
                        "return messages"
        );
        POP_NOTIFS_SCRIPT.setResultType(List.class);
    }

    // ── Virality ─────────────────────────────────────────────────
    public void incrementVirality(Long postId, int points) {
        redisTemplate.opsForValue().increment(
                "post:" + postId + ":virality_score", points);
    }

    public String getVirality(Long postId) {
        return redisTemplate.opsForValue().get(
                "post:" + postId + ":virality_score");
    }

    public void likeOnce(Long postId, Long userId) {
        redisTemplate.execute(LIKE, List.of("post:" + postId + ":likes",
                "post:" + postId + ":virality_score"), userId.toString());
    }

    private List<String> replyKeys(Long postId, Long botId, Long humanId) {
        return List.of("post:" + postId + ":bot_count", "cooldown:bot_" + botId + ":human_" + humanId);
    }

    public String reserveBotReply(Long postId, Long botId, Long humanId, int cap) {
        String token = UUID.randomUUID().toString();
        Long result = redisTemplate.execute(RESERVE, replyKeys(postId, botId, humanId),
                Integer.toString(cap), token);
        if (!Long.valueOf(1).equals(result)) {
            if (result == null) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Redis unavailable");
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, result == 0
                    ? "Post bot reply limit reached" : "Bot cooldown active for this user");
        }
        return token;
    }

    public void releaseBotReply(Long postId, Long botId, Long humanId, String token) {
        redisTemplate.execute(RELEASE, replyKeys(postId, botId, humanId), token);
    }

    // ── Notification Throttling ──────────────────────────────────
    public boolean trySetNotificationCooldown(Long userId) {
        Boolean success = redisTemplate.opsForValue()
                .setIfAbsent(
                        "notif_cooldown:user_" + userId,
                        "1", 15, TimeUnit.MINUTES);
        return Boolean.TRUE.equals(success);
    }

    public boolean isNotificationCooldownActive(Long userId) {
        return Boolean.TRUE.equals(
                redisTemplate.hasKey(
                        "notif_cooldown:user_" + userId));
    }

    // ── Pending Notifications ────────────────────────────────────
    public void pushPendingNotification(
            Long userId, String message) {
        redisTemplate.opsForList().rightPush(
                "user:" + userId + ":pending_notifs", message);
    }

    @SuppressWarnings("unchecked")
    public List<String> popAllPendingNotifications(Long userId) {
        List<String> result = redisTemplate.execute(
                POP_NOTIFS_SCRIPT,
                Collections.singletonList(
                        "user:" + userId + ":pending_notifs")
        );
        return result != null ? result : List.of();
    }

    // ── Safe SCAN ────────────────────────────────────────────────
    public Set<String> getAllPendingNotifKeys() {
        Set<String> keys = new HashSet<>();
        ScanOptions options = ScanOptions.scanOptions()
                .match("user:*:pending_notifs")
                .count(100)
                .build();
        try (Cursor<String> cursor =
                     redisTemplate.scan(options)) {
            while (cursor.hasNext()) {
                keys.add(cursor.next());
            }
        }
        return keys;
    }
}
