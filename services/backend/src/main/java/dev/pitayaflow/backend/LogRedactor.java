package dev.pitayaflow.backend;

import java.util.regex.Pattern;

/**
 * PF-LV-M1 D2: masks credentials in text that is about to be logged (exception messages, child-process
 * diagnostics), then bounds its length. Pure function; it decides nothing about what may be logged.
 *
 * <p>Masked: {@code Bearer …}, {@code Basic …}, {@code sk-…} keys, {@code api key / token / secret /
 * password} followed by {@code =} or {@code :}, and the same names as quoted JSON keys
 * ({@code "apiKey":"…"}). The key name is kept so the line stays readable; only the value becomes ***.
 */
public final class LogRedactor {
    public static final String MASK = "***";
    /** Default bound for one logged message (the review failure line used 400 before). */
    public static final int DEFAULT_MAX = 400;
    // Bounded quantifiers: the input is an arbitrary message, so no unbounded nested repetition.
    private static final String NAME = "(?:api[-_ ]?key|access[-_]?key|[a-z_-]{0,40}token|[a-z_-]{0,40}secret|passw(?:or)?d|pwd)";
    /** A quoted value; an unterminated one (the message was cut inside it) is masked up to the end. */
    private static final Pattern JSON_KEY = Pattern.compile(
            "(\"[a-z0-9_-]{0,40}" + NAME + "[a-z0-9_-]{0,40}\"\\s{0,8}:\\s{0,8})\"(?:[^\"\\\\]|\\\\.)*(?:\"|\\\\?$)", Pattern.CASE_INSENSITIVE);
    private static final Pattern ASSIGNED = Pattern.compile(
            "(\\b[a-z0-9_-]{0,40}" + NAME + "[a-z0-9_-]{0,40}\\s{0,8}[=:]\\s{0,8})(?!\\*\\*\\*)[^\\s,;&\"']+", Pattern.CASE_INSENSITIVE);
    private static final Pattern BEARER = Pattern.compile("(\\bBearer\\s+)[A-Za-z0-9._~+/=-]+", Pattern.CASE_INSENSITIVE);
    private static final Pattern BASIC = Pattern.compile("(\\bBasic\\s+)[A-Za-z0-9+/=]+", Pattern.CASE_INSENSITIVE);
    private static final Pattern SK = Pattern.compile("\\bsk-[A-Za-z0-9_-]{6,}");
    private static final Pattern CONTROL = Pattern.compile("[\\x00-\\x1F\\x7F]+");

    private LogRedactor() {}

    public static String redact(String text) { return redact(text, DEFAULT_MAX); }

    /** Null stays null; otherwise mask, flatten control characters, then cut to {@code max} characters. */
    public static String redact(String text, int max) {
        if (text == null) return null;
        // Bound the work first; anything cut here was never going to be logged.
        String bounded = text.length() <= max * 4 ? text : text.substring(0, max * 4);
        String out = JSON_KEY.matcher(bounded).replaceAll(match -> java.util.regex.Matcher.quoteReplacement(match.group(1) + "\"" + MASK + "\""));
        out = BEARER.matcher(out).replaceAll("$1" + MASK);
        out = BASIC.matcher(out).replaceAll("$1" + MASK);
        out = SK.matcher(out).replaceAll("sk-" + MASK);
        out = ASSIGNED.matcher(out).replaceAll(match -> java.util.regex.Matcher.quoteReplacement(match.group(1) + MASK));
        out = CONTROL.matcher(out).replaceAll(" ");
        return out.length() <= max ? out : out.substring(0, max);
    }
}
