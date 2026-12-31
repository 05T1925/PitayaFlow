package dev.pitayaflow.backend.community;

import com.fasterxml.jackson.annotation.JsonAlias;
import dev.pitayaflow.backend.ApiError;
import dev.pitayaflow.backend.ClientIpResolver;
import dev.pitayaflow.backend.VideoLearningService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.lang.Nullable;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/** REST protocol adapter for the public video learning community and real-time danmu rooms. */
@RestController
@ConditionalOnProperty(name = "pf.role", havingValue = "api", matchIfMissing = true)
@RequestMapping("/api/v1/community")
public final class CommunityController {
    public record BindChannelRequest(
            @JsonAlias({"channel_slug", "channelSlug", "slug"}) String channelSlug) {}

    public record WatchHistoryRequest(
            @JsonAlias("source_version") long sourceVersion,
            @JsonAlias({"position_ms", "positionMs"}) long positionMs,
            @JsonAlias({"duration_ms", "durationMs"}) @Nullable Long durationMs,
            @Nullable Boolean completed) {}

    public record CommentRequest(
            @JsonAlias("source_version") long sourceVersion,
            String body,
            @JsonAlias({"parent_id", "parentId"}) @Nullable String parentId,
            @JsonAlias({"reply_to_user_id", "replyToUserId"}) @Nullable Long replyToUserId) {}

    private final CommunityService community;
    private final DanmuRoomBroadcaster broadcaster;
    private final VideoLearningService learning;
    private final ClientIpResolver ipResolver;

    public CommunityController(
            CommunityService community,
            DanmuRoomBroadcaster broadcaster,
            ClientIpResolver ipResolver) {
        this(community, broadcaster, ipResolver, null);
    }

    @Autowired
    public CommunityController(
            CommunityService community,
            DanmuRoomBroadcaster broadcaster,
            ClientIpResolver ipResolver,
            @Nullable VideoLearningService learning) {
        this.community = community;
        this.broadcaster = broadcaster;
        this.ipResolver = ipResolver;
        this.learning = learning;
    }

    public CommunityController(CommunityService community, DanmuRoomBroadcaster broadcaster) {
        this(community, broadcaster, new ClientIpResolver(false, 1), null);
    }

    private static long requireUser(HttpServletRequest req) {
        Object value = req.getAttribute("pf_user_id");
        if (!(value instanceof Number num)) {
            throw ApiError.unauthorized();
        }
        return num.longValue();
    }

    @Nullable
    private static Long optionalUser(HttpServletRequest req) {
        Object value = req == null ? null : req.getAttribute("pf_user_id");
        return value instanceof Number num ? num.longValue() : null;
    }

    @GetMapping("/channels")
    public Map<String, Object> channels() {
        List<Map<String, Object>> items = community.listChannels();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("count", items.size());
        body.put("items", items);
        return body;
    }

    @GetMapping("/feed")
    public Map<String, Object> feed(
            @RequestParam(required = false) String channel,
            @RequestParam(required = false) String q,
            @RequestParam(required = false) String sort,
            @RequestParam(required = false) String beforeCreatedAt,
            @RequestParam(required = false) String beforeId,
            @RequestParam(required = false) Long beforeMetric,
            @RequestParam(defaultValue = "" + CommunityService.FEED_DEFAULT_LIMIT) int limit,
            HttpServletRequest req) {
        return community.feed(channel, q, beforeCreatedAt, beforeId, beforeMetric, limit, optionalUser(req), sort);
    }

    @GetMapping("/trending")
    public Map<String, Object> trending(
            @RequestParam(defaultValue = "10") int limit) {
        return community.trending(limit);
    }

    @GetMapping("/my-videos")
    public Map<String, Object> myVideos(
            @RequestParam(defaultValue = "50") int limit,
            HttpServletRequest req) {
        return community.myVideos(requireUser(req), limit);
    }

    @PutMapping("/videos/{videoId}/channel")
    public Map<String, Object> bindChannel(
            @PathVariable String videoId,
            @RequestBody BindChannelRequest input,
            HttpServletRequest req) {
        if (input == null) {
            throw ApiError.bad("request body is required");
        }
        return community.bindVideoChannel(requireUser(req), videoId, input.channelSlug());
    }

    @PostMapping("/videos/{videoId}/reactions/{kind}")
    public Map<String, Object> addReaction(
            @PathVariable String videoId,
            @PathVariable String kind,
            HttpServletRequest req) {
        return community.addReaction(requireUser(req), videoId, kind);
    }

    @DeleteMapping("/videos/{videoId}/reactions/{kind}")
    public Map<String, Object> removeReaction(
            @PathVariable String videoId,
            @PathVariable String kind,
            HttpServletRequest req) {
        return community.removeReaction(requireUser(req), videoId, kind);
    }

    @PostMapping("/users/{targetUserId}/follow")
    public Map<String, Object> follow(
            @PathVariable long targetUserId,
            HttpServletRequest req) {
        return community.follow(requireUser(req), targetUserId);
    }

    @DeleteMapping("/users/{targetUserId}/follow")
    public Map<String, Object> unfollow(
            @PathVariable long targetUserId,
            HttpServletRequest req) {
        return community.unfollow(requireUser(req), targetUserId);
    }

    @GetMapping("/users/{targetUserId}/space")
    public Map<String, Object> userSpace(
            @PathVariable long targetUserId,
            HttpServletRequest req) {
        return community.userSpace(targetUserId, optionalUser(req));
    }

    @PutMapping("/history/{videoId}")
    public Map<String, Object> upsertHistory(
            @PathVariable String videoId,
            @RequestBody WatchHistoryRequest input,
            HttpServletRequest req) {
        if (input == null) {
            throw ApiError.bad("request body is required");
        }
        return community.upsertWatchHistory(
                requireUser(req), videoId, input.sourceVersion(), input.positionMs(), input.durationMs(), input.completed());
    }

    @GetMapping("/history")
    public Map<String, Object> history(HttpServletRequest req) {
        List<Map<String, Object>> items = community.listWatchHistory(requireUser(req));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("count", items.size());
        body.put("items", items);
        return body;
    }

    @DeleteMapping("/history/{videoId}")
    public Map<String, Object> deleteHistoryItem(@PathVariable String videoId, HttpServletRequest req) {
        return community.deleteWatchHistoryItem(requireUser(req), videoId);
    }

    @DeleteMapping("/history")
    public Map<String, Object> clearHistory(HttpServletRequest req) {
        return community.clearWatchHistory(requireUser(req));
    }

    @GetMapping("/feed/following")
    public Map<String, Object> followingFeed(
            @RequestParam(defaultValue = "20") int limit,
            HttpServletRequest req) {
        return community.followingFeed(requireUser(req), limit);
    }

    @GetMapping("/me/following")
    public Map<String, Object> myFollowing(
            @RequestParam(defaultValue = "50") int limit,
            HttpServletRequest req) {
        return community.myFollowing(requireUser(req), limit);
    }

    @GetMapping("/me/reactions")
    public Map<String, Object> myReactions(
            @RequestParam(defaultValue = "FAVORITE") String kind,
            @RequestParam(defaultValue = "50") int limit,
            HttpServletRequest req) {
        return community.myReactions(requireUser(req), kind, limit);
    }

    @GetMapping("/videos/{videoId}/related")
    public Map<String, Object> related(
            @PathVariable String videoId,
            @RequestParam(defaultValue = "6") int limit) {
        return community.relatedVideos(videoId, limit);
    }

    @GetMapping("/videos/{videoId}/comments")
    public Map<String, Object> comments(
            @PathVariable String videoId,
            @RequestParam(defaultValue = "latest") String sort,
            @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "20") int limit,
            HttpServletRequest req) {
        return community.listComments(videoId, optionalUser(req), sort, cursor, limit);
    }

    @GetMapping("/videos/{videoId}/comments/{rootId}/replies")
    public Map<String, Object> replies(
            @PathVariable String videoId,
            @PathVariable String rootId,
            @RequestParam(required = false) String cursor,
            @RequestParam(required = false) String afterReplyId,
            @RequestParam(defaultValue = "10") int limit,
            HttpServletRequest req) {
        return community.listReplies(videoId, rootId, optionalUser(req), cursor, afterReplyId, limit);
    }

    @PostMapping("/comments/{commentId}/like")
    public Map<String, Object> likeComment(@PathVariable String commentId, HttpServletRequest req) {
        return community.setCommentLike(requireUser(req), commentId, true);
    }

    @DeleteMapping("/comments/{commentId}/like")
    public Map<String, Object> unlikeComment(@PathVariable String commentId, HttpServletRequest req) {
        return community.setCommentLike(requireUser(req), commentId, false);
    }

    @PutMapping("/videos/{videoId}/comments/{commentId}/pin")
    public Map<String, Object> pinComment(
            @PathVariable String videoId,
            @PathVariable String commentId,
            HttpServletRequest req) {
        return community.pinComment(requireUser(req), videoId, commentId, true);
    }

    @DeleteMapping("/videos/{videoId}/comments/{commentId}/pin")
    public Map<String, Object> unpinComment(
            @PathVariable String videoId,
            @PathVariable String commentId,
            HttpServletRequest req) {
        return community.pinComment(requireUser(req), videoId, commentId, false);
    }

    @PostMapping("/videos/{videoId}/comments")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> postComment(
            @PathVariable String videoId,
            @RequestBody CommentRequest input,
            HttpServletRequest req) {
        if (input == null) {
            throw ApiError.bad("request body is required");
        }
        return community.postComment(
                requireUser(req), videoId, input.sourceVersion(), input.body(), input.parentId(), input.replyToUserId());
    }

    public record CommentEditRequest(String body) {}

    @org.springframework.web.bind.annotation.PatchMapping("/comments/{commentId}")
    public Map<String, Object> editComment(
            @PathVariable String commentId,
            @RequestBody CommentEditRequest input,
            HttpServletRequest req) {
        return community.editComment(requireUser(req), commentId, input == null ? "" : input.body());
    }

    @DeleteMapping("/comments/{commentId}")
    public Map<String, Object> deleteComment(
            @PathVariable String commentId,
            HttpServletRequest req) {
        return community.deleteComment(requireUser(req), commentId);
    }

    public record ProfileUpdateRequest(String bio) {}

    public record SeriesCreateRequest(String title, String description, List<String> video_ids) {}

    public record SeriesItemRequest(@JsonAlias({"video_id", "videoId"}) String videoId, @JsonAlias({"part_title", "partTitle"}) @Nullable String partTitle) {}

    public record FavoriteFolderRequest(String name, @Nullable String description) {}

    @org.springframework.web.bind.annotation.PatchMapping("/me/profile")
    public Map<String, Object> updateProfile(@RequestBody ProfileUpdateRequest input, HttpServletRequest req) {
        return community.updateMyProfile(requireUser(req), input == null ? "" : input.bio());
    }

    @GetMapping("/me/folders")
    public Map<String, Object> listFolders(HttpServletRequest req) {
        return community.listFavoriteFolders(requireUser(req));
    }

    @PostMapping("/me/folders")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> createFolder(@RequestBody FavoriteFolderRequest input, HttpServletRequest req) {
        if (input == null) throw ApiError.bad("request body is required");
        return community.createFavoriteFolder(requireUser(req), input.name(), input.description());
    }

    @org.springframework.web.bind.annotation.PatchMapping("/me/folders/{folderId}")
    public Map<String, Object> updateFolder(
            @PathVariable String folderId,
            @RequestBody FavoriteFolderRequest input,
            HttpServletRequest req) {
        if (input == null) throw ApiError.bad("request body is required");
        return community.updateFavoriteFolder(requireUser(req), folderId, input.name(), input.description());
    }

    @DeleteMapping("/me/folders/{folderId}")
    public Map<String, Object> deleteFolder(@PathVariable String folderId, HttpServletRequest req) {
        return community.deleteFavoriteFolder(requireUser(req), folderId);
    }

    @PutMapping("/me/folders/{folderId}/videos/{videoId}")
    public Map<String, Object> addVideoToFolder(
            @PathVariable String folderId,
            @PathVariable String videoId,
            HttpServletRequest req) {
        return community.addVideoToFolder(requireUser(req), folderId, videoId);
    }

    @DeleteMapping("/me/folders/{folderId}/videos/{videoId}")
    public Map<String, Object> removeVideoFromFolder(
            @PathVariable String folderId,
            @PathVariable String videoId,
            HttpServletRequest req) {
        return community.removeVideoFromFolder(requireUser(req), folderId, videoId);
    }

    @GetMapping("/me/folders/{folderId}/videos")
    public Map<String, Object> listFolderVideos(
            @PathVariable String folderId,
            @RequestParam(defaultValue = "50") int limit,
            HttpServletRequest req) {
        return community.listFolderVideos(requireUser(req), folderId, limit);
    }

    @GetMapping("/series")
    public Map<String, Object> listSeries(
            @RequestParam(required = false) Long ownerId,
            @RequestParam(defaultValue = "20") int limit) {
        return community.listSeries(ownerId, limit);
    }

    @PostMapping("/series")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> createSeries(@RequestBody SeriesCreateRequest input, HttpServletRequest req) {
        if (input == null) {
            throw ApiError.bad("request body is required");
        }
        return community.createSeries(requireUser(req), input.title(), input.description(), input.video_ids());
    }

    @org.springframework.web.bind.annotation.PatchMapping("/series/{seriesId}")
    public Map<String, Object> updateSeries(
            @PathVariable String seriesId,
            @RequestBody SeriesCreateRequest input,
            HttpServletRequest req) {
        if (input == null) {
            throw ApiError.bad("request body is required");
        }
        return community.updateSeries(requireUser(req), seriesId, input.title(), input.description(), input.video_ids());
    }

    @PostMapping("/series/{seriesId}/items")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> addSeriesItem(
            @PathVariable String seriesId,
            @RequestBody SeriesItemRequest input,
            HttpServletRequest req) {
        if (input == null) {
            throw ApiError.bad("request body is required");
        }
        return community.addSeriesItem(requireUser(req), seriesId, input.videoId(), input.partTitle());
    }

    @DeleteMapping("/series/{seriesId}/items/{videoId}")
    public Map<String, Object> removeSeriesItem(
            @PathVariable String seriesId,
            @PathVariable String videoId,
            HttpServletRequest req) {
        return community.removeSeriesItem(requireUser(req), seriesId, videoId);
    }

    @DeleteMapping("/series/{seriesId}")
    public Map<String, Object> deleteSeries(@PathVariable String seriesId, HttpServletRequest req) {
        return community.deleteSeries(requireUser(req), seriesId);
    }

    @GetMapping("/videos/{videoId}/series")
    public Map<String, Object> videoSeries(@PathVariable String videoId) {
        return community.videoSeries(videoId);
    }

    @GetMapping("/videos/{videoId}/presence")
    public Map<String, Object> videoPresence(@PathVariable String videoId) {
        community.requirePublishedVideo(videoId);
        return broadcaster.presenceView(videoId);
    }

    @GetMapping("/creator/overview")
    public Map<String, Object> creatorOverview(HttpServletRequest req) {
        return community.creatorOverview(requireUser(req));
    }

    @GetMapping(value = "/videos/{videoId}/danmu/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter danmuStream(@PathVariable String videoId,
            @RequestParam(required = false) Long afterMs,
            @RequestParam(required = false) Long afterId,
            @RequestParam(required = false) String lastEventId,
            HttpServletRequest req) {
        community.requirePublishedVideo(videoId);
        long currentVersion = learning != null ? learning.currentPublishedVersion(videoId) : 0L;
        SseEmitter emitter = broadcaster.subscribe(videoId, optionalUser(req), ipResolver.resolve(req), currentVersion);
        if (learning == null) return emitter;
        try {
            String rawCursor = lastEventId == null || lastEventId.isBlank()
                    ? req.getHeader("Last-Event-ID") : lastEventId;
            DanmuCursor cursor = parseCursor(rawCursor);
            if (cursor != null && cursor.version() != currentVersion) {
                broadcaster.sendVersionChanged(videoId, emitter, cursor.version(), currentVersion);
            } else if (cursor != null || afterMs != null || afterId != null) {
                long resumeMs = cursor == null ? (afterMs == null ? 0L : afterMs) : cursor.playbackMs();
                long resumeId = cursor == null ? (afterId == null ? 0L : afterId) : cursor.danmuId();
                if (resumeMs >= 0 && resumeId >= 0) {
                    Map<String, Object> page = learning.window(videoId, currentVersion, resumeMs, resumeId, 200);
                    Object rows = page.get("items");
                    if (rows instanceof List<?> list) {
                        @SuppressWarnings("unchecked") List<Map<String, Object>> typed = (List<Map<String, Object>>) list;
                        broadcaster.sendRecovery(videoId, emitter, typed);
                    }
                }
            }
            return emitter;
        } catch (RuntimeException failure) {
            broadcaster.unsubscribeIfPresent(videoId, emitter);
            throw failure;
        }
    }

    public SseEmitter danmuStream(String videoId, HttpServletRequest req) {
        return danmuStream(videoId, null, null, null, req);
    }

    public record DanmuCursor(long version, long playbackMs, long danmuId) {}

    @Nullable
    public static DanmuCursor parseCursor(@Nullable String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            String[] parts = raw.trim().split(":", -1);
            if (parts.length != 3 || !parts[0].startsWith("v")) return null;
            long version = Long.parseLong(parts[0].substring(1));
            long playback = Long.parseLong(parts[1]);
            long id = Long.parseLong(parts[2]);
            return version > 0 && playback >= 0 && id >= 0 ? new DanmuCursor(version, playback, id) : null;
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    @GetMapping("/videos/{videoId}/danmu/density")
    public Map<String, Object> danmuDensity(
            @PathVariable String videoId,
            @RequestParam(required = false) Long sourceVersion,
            @RequestParam(defaultValue = "60") int buckets) {
        return community.danmuDensity(videoId, sourceVersion, buckets);
    }
}
