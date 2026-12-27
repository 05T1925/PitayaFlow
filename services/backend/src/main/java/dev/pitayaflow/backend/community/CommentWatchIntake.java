package dev.pitayaflow.backend.community;

/**
 * Decoupled hook notified when a viewer posts a comment on a published public video,
 * allowing the creator comment-watch module to classify and enqueue it without introducing
 * a circular dependency between {@code community} and {@code watch}.
 */
@FunctionalInterface
public interface CommentWatchIntake {
    void onCommentPublished(
            String videoId,
            long videoOwnerId,
            String commentId,
            long commentAuthorId,
            String body);
}
