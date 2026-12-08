package com.Vaish.SpringSentinel.service;

import com.Vaish.SpringSentinel.model.*;
import com.Vaish.SpringSentinel.repository.*;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.server.ResponseStatusException;

@Slf4j
@Service
@RequiredArgsConstructor
public class PostService {
    private final PostRepository postRepository;
    private final CommentRepository commentRepository;
    private final UserRepository userRepository;
    private final BotRespository botRepository;
    private final RedisService redisService;
    private final NotificationService notificationService;

    private static final int MAX_BOT_REPLIES = 100;
    private static final int MAX_DEPTH = 20;

    private User resolveUser(String username) {
        return userRepository.findByUsername(username)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Unknown user"));
    }

    public Post requirePost(Long postId) {
        return postRepository.findById(postId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Post not found"));
    }

    private int calculateDepth(Long postId, Long parentId) {
        if (parentId == null) return 0;
        Comment parent = commentRepository.findById(parentId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Parent comment not found"));
        if (!postId.equals(parent.getPostId())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Parent belongs to another post");
        }
        if (parent.getDepthLevel() >= MAX_DEPTH) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Max comment depth of 20 exceeded");
        }
        return parent.getDepthLevel() + 1;
    }

    public Post createPost(Post post, String username) {
        post.setAuthorId(resolveUser(username).getId());
        post.setAuthorType("USER");
        return postRepository.save(post);
    }

    @Transactional
    public Comment addComment(Long postId, Comment comment, String username) {
        User caller = resolveUser(username);
        boolean bot = "BOT".equalsIgnoreCase(comment.getAuthorType());
        if (bot && caller.getRole() != Role.ADMIN) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Only admins can post as a bot");
        }
        Post post = requirePost(postId);
        comment.setPostId(postId);
        comment.setDepthLevel(calculateDepth(postId, comment.getParentCommentId()));

        if (bot) {
            Long botId = comment.getAuthorId();
            if (botId == null || botId <= 0) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "A positive bot ID is required");
            }
            if (!botRepository.existsById(botId)) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Bot not found");
            }
            comment.setAuthorType("BOT");
            reserveReply(postId, botId, post.getAuthorId());
        } else {
            if (comment.getAuthorType() != null && !"USER".equalsIgnoreCase(comment.getAuthorType())) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Author type must be USER or BOT");
            }
            comment.setAuthorId(caller.getId());
            comment.setAuthorType("USER");
        }
        Comment saved = commentRepository.saveAndFlush(comment);
        // Only committed comments contribute to scores and notifications.
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                try {
                    redisService.incrementVirality(postId, bot ? 1 : 50);
                    if (bot) {
                        notificationService.handleBotInteraction(post.getAuthorId(),
                                "Bot " + saved.getAuthorId() + " replied to your post");
                    }
                } catch (RuntimeException ex) {
                    log.error("Redis update failed after committing comment {}", saved.getId(), ex);
                }
            }
        });
        return saved;
    }

    private void reserveReply(Long postId, Long botId, Long humanId) {
        String token = redisService.reserveBotReply(postId, botId, humanId, MAX_BOT_REPLIES);
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                if (status == STATUS_ROLLED_BACK) {
                    redisService.releaseBotReply(postId, botId, humanId, token);
                }
            }
        });
    }

    public void likePost(Long postId, String username) {
        User caller = resolveUser(username);
        requirePost(postId);
        redisService.likeOnce(postId, caller.getId());
    }
}
