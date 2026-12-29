package dev.pitayaflow.backend.community;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/**
 * S21 长片真栈灌数据时复现的 AB-BA 死锁回归：弹幕微批先锁 pf_video_stats 再共享锁 pf_public_video，
 * 发评论事务若在持有 pf_public_video 排他锁时再更新 pf_video_stats，两者会互相等待。
 * 约束：发评论事务体内不得同步统计行，只能像删评论一样在提交后同步。
 */
class S21CommentLockOrderTest {
    private static String source() throws Exception {
        return Files.readString(Path.of("src/main/java/dev/pitayaflow/backend/community/CommunityService.java"));
    }

    @Test
    void postCommentTransactionDoesNotTouchStatsRowWhileHoldingVideoLock() throws Exception {
        String src = source();
        int start = src.indexOf("CommentRecord saved = Objects.requireNonNull(transaction.execute(tx -> {");
        int end = src.indexOf("\"postComment transaction returned null\"", start);
        assertTrue(start > 0 && end > start, "postComment transaction block not found");
        String body = src.substring(start, end);
        assertTrue(body.contains("FOR UPDATE"), "the transaction still takes the video row lock");
        assertFalse(body.contains("syncCommentCountStat("), "stats sync must run after commit");
        assertFalse(body.contains("pf_video_stats"), "no stats-row write inside the video-locked transaction");
        String after = src.substring(end, Math.min(src.length(), end + 400));
        assertTrue(after.contains("syncCommentCountStat(cleanVideoId, sourceVersion);"), "post-commit sync is present");
    }

    @Test
    void statsSyncRetriesLockConflictsInsteadOfFailingTheCommittedComment() throws Exception {
        String src = source();
        int start = src.indexOf("private void syncCommentCountStat(");
        String body = src.substring(start, src.indexOf("private void bumpCommentRevision(", start));
        assertTrue(body.contains("PessimisticLockingFailureException"), "lock conflicts are handled");
        assertTrue(body.contains("attempt <= 3"), "retry is bounded");
    }
}
