package dev.pitayaflow.backend;

import java.util.List;

/**
 * Package-cycle-free domain event published after comment-watch batch approval or undo so the
 * community package can evict comment/feed caches and dispatch reply notifications without
 * introducing a watch -> community package dependency cycle.
 */
public record CommentWatchBatchEvent(
        String videoId,
        long sourceVersion,
        String action,
        long actorId,
        List<Long> notifiedUserIds) {}
