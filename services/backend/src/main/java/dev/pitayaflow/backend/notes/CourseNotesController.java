package dev.pitayaflow.backend.notes;

import com.fasterxml.jackson.annotation.JsonAlias;
import dev.pitayaflow.backend.ApiError;
import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.lang.Nullable;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Authenticated REST controller for deterministic chapter-planned course notes. */
@RestController
@ConditionalOnProperty(name = "pf.role", havingValue = "api", matchIfMissing = true)
@RequestMapping("/api/v1")
public final class CourseNotesController {
    public record GenerateRequest(@JsonAlias("source_version") long sourceVersion,
            @JsonAlias({"generation_mode", "generationMode"}) @Nullable String generationMode) {
        public GenerateRequest(long sourceVersion) { this(sourceVersion, null); }
    }

    public record ReviseChapterRequest(@Nullable String instruction,
            @JsonAlias({"generation_mode", "generationMode"}) @Nullable String generationMode) {
        public ReviseChapterRequest(@Nullable String instruction) { this(instruction, null); }
    }

    private final CourseNotesService notes;

    public CourseNotesController(CourseNotesService notes) {
        this.notes = notes;
    }

    private static long owner(HttpServletRequest req) {
        Object value = req.getAttribute("pf_user_id");
        if (!(value instanceof Number id)) {
            throw ApiError.unauthorized();
        }
        return id.longValue();
    }

    @PostMapping("/videos/{videoId}/course-notes")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> generate(
            @PathVariable String videoId,
            @RequestBody(required = false) @Nullable GenerateRequest input,
            HttpServletRequest req) {
        long version = input == null ? 0L : input.sourceVersion();
        return notes.generate(owner(req), videoId, version, input == null ? null : input.generationMode());
    }

    @GetMapping("/videos/{videoId}/course-notes")
    public Map<String, Object> latest(@PathVariable String videoId, HttpServletRequest req) {
        Map<String, Object> found = notes.latestForVideo(owner(req), videoId);
        if (found == null) {
            Map<String, Object> empty = new LinkedHashMap<>();
            empty.put("exists", false);
            empty.put("video_id", videoId);
            return empty;
        }
        found.put("exists", true);
        return found;
    }

    @GetMapping("/course-notes/{notesId}")
    public Map<String, Object> detail(@PathVariable String notesId, HttpServletRequest req) {
        return notes.detail(owner(req), notesId);
    }

    @PostMapping("/course-notes/{notesId}/chapters/{chapterNo}/revise")
    public Map<String, Object> reviseChapter(
            @PathVariable String notesId,
            @PathVariable int chapterNo,
            @RequestBody(required = false) @Nullable ReviseChapterRequest input,
            HttpServletRequest req) {
        return notes.reviseChapter(owner(req), notesId, chapterNo, input == null ? null : input.instruction(),
                input == null ? null : input.generationMode());
    }
}
