package dev.pitayaflow.backend;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.web.util.HtmlUtils;

/** Pure WebVTT parser used by the author subtitle import boundary. */
final class WebVttParser {
    private static final Pattern TIME = Pattern.compile("(?:(\\d{2,9}):)?(\\d{2}):(\\d{2})\\.(\\d{3})");
    private static final int MAX_CUES = 20_000;
    private WebVttParser() {}

    record Cue(long startMs, long endMs, String text) {}
    record Result(List<Cue> cues, int rejected, int ignoredBlocks) {}

    static Result parse(String raw) {
        if (raw == null || raw.isEmpty()) return new Result(List.of(), 0, 0);
        String normalized = raw.replace("\r\n", "\n").replace('\r', '\n');
        String[] lines = normalized.split("\\n", -1);
        String header = lines[0].replace("\uFEFF", "");
        if (!header.matches("WEBVTT(?:[ \\t].*)?")) throw ApiError.bad("CAPTION_IMPORT_INVALID");
        int index = 1;
        while (index < lines.length && !lines[index].isBlank()) index++;
        List<Cue> cues = new ArrayList<>();
        int rejected = 0, ignored = 0;
        long previousStart = -1;
        while (index < lines.length) {
            while (index < lines.length && lines[index].trim().isEmpty()) index++;
            if (index >= lines.length) break;
            String line = lines[index].trim();
            if (line.equals("NOTE") || line.startsWith("NOTE ")) {
                ignored++; index++;
                while (index < lines.length && !lines[index].trim().isEmpty()) index++;
                continue;
            }
            if (line.equals("STYLE") || line.equals("REGION")) {
                ignored++; index++;
                while (index < lines.length && !lines[index].trim().isEmpty()) index++;
                continue;
            }
            if (!line.contains("-->") && index + 1 < lines.length) index++;
            if (index >= lines.length || !lines[index].contains("-->")) {
                rejected++;
                while (index < lines.length && !lines[index].isBlank()) index++;
                continue;
            }
            String timing = lines[index++];
            String[] bounds = timing.split("-->", 2);
            Long start = parseTime(bounds[0].trim());
            String endPart = bounds[1].trim();
            endPart = endPart.split("\\s+", 2)[0];
            Long end = parseTime(endPart);
            List<String> text = new ArrayList<>();
            while (index < lines.length && !lines[index].trim().isEmpty()) text.add(lines[index++]);
            String cueText = decode(String.join("\n", text)).strip();
            if (start == null || end == null || end <= start || cueText.isEmpty() || start < previousStart) rejected++;
            else { cues.add(new Cue(start, end, cueText)); previousStart = start; }
            if (cues.size() + rejected > MAX_CUES) throw ApiError.bad("CAPTION_CUE_LIMIT");
        }
        return new Result(List.copyOf(cues), rejected, ignored);
    }

    private static Long parseTime(String value) {
        Matcher matcher = TIME.matcher(value);
        if (!matcher.matches()) return null;
        long hours = matcher.group(1) == null ? 0 : Long.parseLong(matcher.group(1));
        long minutes = Long.parseLong(matcher.group(2));
        long seconds = Long.parseLong(matcher.group(3));
        if (minutes > 59 || seconds > 59) return null;
        return hours * 3_600_000L + minutes * 60_000L + seconds * 1_000L + Long.parseLong(matcher.group(4));
    }

    private static String decode(String value) {
        // WebVTT markup and inline timestamps are presentation, not spoken source text.
        return HtmlUtils.htmlUnescape(value.replaceAll("<[^>]*>", ""));
    }
}
