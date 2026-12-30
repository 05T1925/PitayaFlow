package dev.pitayaflow.backend;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * PF-LV-12: in-video search over the units of one video version, without any model or agent.
 *
 * <p>Only {@code pf_video_segment} rows of the requested (video, source version) that are not
 * INTERACTION are read; danmu are never read. The text rules follow the LV-01 LIKE2 arm
 * ({@code scripts/dev/lv-probes/retrieval-lib.mjs}): NFKC, lower case, letter/digit runs with
 * whitespace and punctuation as delimiters, character bigrams inside each run.
 * <ul>
 *   <li>QUESTION (default): every distinct bigram (at most 64) is one {@code LIKE}; the score is the
 *       number that match; rows are ordered by score, start, id. A whitespace token that contains a LIKE
 *       metacharacter ({@code %}, {@code _}, {@code \}) is also required literally, so "100%" only finds
 *       "100%" (R6) and never "100".</li>
 *   <li>KEYWORD ("精确词"): whitespace-separated words, each matched as a whole; every word must match.</li>
 * </ul>
 * Every user string travels as a bound parameter with {@code %}, {@code _} and {@code \} escaped, so no
 * input can widen a pattern. A query whose letters and digits add up to fewer than two characters is an
 * empty list (200), never a match-all. The score is used for ordering only and never returned.
 *
 * <p>Visibility is checked before and after the read, as {@code VideoLearningService.ask} does: the
 * public scope needs PUBLISHED at the requested version; the owner scope needs the owner, the
 * requested version and a status other than WITHDRAWN. Anything else is a 404.
 */
@Service
final class VideoSearchService {
    private static final Logger log=LoggerFactory.getLogger(VideoSearchService.class);
    static final int MAX_QUERY_CHARS=100,MAX_TERMS=64,LIMIT=20,SNIPPET_CHARS=120;

    enum Mode {
        QUESTION,KEYWORD;
        /** Absent or empty is QUESTION; anything other than the two names is null (a 400 for the caller). */
        static Mode parse(String value) {
            if(value==null||value.isEmpty())return QUESTION;
            for(Mode mode:values()){if(mode.name().equals(value))return mode;}
            return null;
        }
    }
    /** Who asks, and through which door: the public endpoint or the owner's {@code mine/} endpoint. */
    record Viewer(long userId,boolean ownerScope) {
        static Viewer learner(long userId) {return new Viewer(userId,false);}
        static Viewer owner(long userId) {return new Viewer(userId,true);}
    }
    /** One parameterised statement; {@code anchors} are the normalised terms used to place the snippet. */
    record Plan(String sql,List<Object> args,List<String> anchors) {}

    private static final Pattern RUN=Pattern.compile("[\\p{L}\\p{N}]+");
    private static final Pattern SPACE=Pattern.compile("(?U)\\s+");
    private static final String COLUMNS="SELECT id,start_ms,end_ms,source_type,origin,time_precision,text_content";
    /**
     * The (video_id, source_version) prefix is shared by idx_video_segment_source (V11) and
     * uk_video_segment_unit (V18); the hint keeps the plan on the V11 index (R7) whichever the optimiser
     * would otherwise pick.
     */
    private static final String SOURCE=" FROM pf_video_segment FORCE INDEX (idx_video_segment_source)"
            + " WHERE video_id=? AND source_version=? AND source_type<>'INTERACTION' AND "
            + VideoSegmentOrigin.QUOTABLE_SQL;
    private static final String LIKE="text_content LIKE ? ESCAPE '\\\\'";

    private final JdbcTemplate db;
    private final PublicVideoService videos;
    /** Test seam between the read and the second visibility check; a no-op in production. */
    private final Runnable afterQuery;

    @Autowired VideoSearchService(JdbcTemplate db,PublicVideoService videos) {this(db,videos,()->{});}
    VideoSearchService(JdbcTemplate db,PublicVideoService videos,Runnable afterQuery) {
        this.db=db;this.videos=videos;this.afterQuery=afterQuery;
    }

    Map<String,Object> search(String videoId,long sourceVersion,String query,String modeName,Viewer viewer) {
        String scope=viewer.ownerScope()?"owner":"public";
        if(query==null||query.isEmpty()||query.codePointCount(0,query.length())>MAX_QUERY_CHARS) {
            rejected("length",scope);
            throw ApiError.bad("search query must be 1 to "+MAX_QUERY_CHARS+" characters");
        }
        Mode mode=Mode.parse(modeName);
        if(mode==null) {
            rejected("mode",scope);
            throw ApiError.bad("mode must be QUESTION or KEYWORD");
        }
        long revision = visibleRevision(videoId, sourceVersion, viewer);
        Plan plan=plan(videoId,sourceVersion,query,mode);
        List<Map<String,Object>> items=plan==null?List.of()
                :db.query(plan.sql(),(rs,row)->item(rs,row+1,plan.anchors()),plan.args().toArray());
        afterQuery.run();
        // Recheck after the read: an older request cannot hand out units of a withdrawn or replaced version.
        if (visibleRevision(videoId, sourceVersion, viewer) != revision) {
            throw ApiError.conflict("SOURCE_REVISION_CHANGED");
        }
        var out=new LinkedHashMap<String,Object>();
        out.put("video_id",videoId);
        out.put("source_version",sourceVersion);
        out.put("mode",mode.name());
        out.put("items",items);
        return out;
    }

    /**
     * PF-LV-13: segment ids of a QUESTION-mode search in rank order (score, start, id), at most
     * {@link #LIMIT}. No visibility check here: the video-qa tool endpoint has already bound the grant,
     * the job and a PUBLISHED video at this version, and it never returns the score.
     */
    List<Long> rankedSegmentIds(String videoId,long version,String query) {
        Plan plan=plan(videoId,version,query,Mode.QUESTION);
        if(plan==null)return List.of();
        return db.query(plan.sql(),(rs,row)->rs.getLong("id"),plan.args().toArray());
    }

    private long visibleRevision(String videoId,long version,Viewer viewer) {
        if(viewer.ownerScope()) {
            var video=videos.owned(videoId,viewer.userId());
            if(video.version()!=version||"WITHDRAWN".equals(video.status()))throw ApiError.missing();
        } else {
            var video=videos.visible(videoId);
            if(video.version()!=version)throw ApiError.missing();
        }
        // 字幕可在视频版本不变时替换，检索前后必须读取同一证据修订。
        var revisions = db.queryForList("SELECT evidence_revision FROM pf_public_video WHERE id=? AND source_version=?",
                Long.class, videoId, version);
        if (revisions.size() != 1) throw ApiError.missing();
        return revisions.getFirst();
    }

    /** Counted through the structured log line, like the other *_rejected events; the query text is never logged. */
    private static void rejected(String reason,String scope) {
        log.info("search_query_rejected reason={} scope={}",reason,scope);
    }

    private static Map<String,Object> item(java.sql.ResultSet rs,int rank,List<String> anchors) throws java.sql.SQLException {
        var item=new LinkedHashMap<String,Object>();
        item.put("segment_id",rs.getLong("id"));
        item.put("start_ms",rs.getLong("start_ms"));
        item.put("end_ms",rs.getLong("end_ms"));
        item.put("source_type",rs.getString("source_type"));
        String origin = VideoSegmentOrigin.wire(rs.getString("origin"));
        item.put("origin",origin);
        item.put("time_precision",VideoSegmentOrigin.resolveTimePrecision(origin,rs.getString("time_precision")));
        item.put("snippet",snippet(rs.getString("text_content"),anchors));
        item.put("rank",rank);
        return item;
    }

    // ---------------------------------------------------------------- text rules (pure)

    static String normalize(String text) {
        return Normalizer.normalize(text==null?"":text,Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
    }
    /** Maximal letter/digit runs of the normalised text. */
    static List<String> runs(String text) {
        var out=new ArrayList<String>();
        Matcher matcher=RUN.matcher(normalize(text));
        while(matcher.find())out.add(matcher.group());
        return out;
    }
    /** Letters and digits only; below 2 the query has nothing to search for. */
    static int meaningfulLength(String query) {
        int length=0;
        for(String run:runs(query))length+=run.codePointCount(0,run.length());
        return length;
    }
    /** Distinct bigrams inside each run, in first-seen order, at most {@link #MAX_TERMS}. */
    static List<String> questionGrams(String query) {
        var out=new LinkedHashSet<String>();
        for(String run:runs(query)) {
            int[] points=run.codePoints().toArray();
            for(int index=0;index+1<points.length;index++) {
                out.add(new String(points,index,2));
                if(out.size()==MAX_TERMS)return List.copyOf(out);
            }
        }
        return List.copyOf(out);
    }
    /** Normalised whitespace-separated words, distinct, at most {@link #MAX_TERMS}; symbols stay in the word. */
    static List<String> keywordTerms(String query) {
        var out=new LinkedHashSet<String>();
        for(String word:SPACE.split(normalize(query))) {
            if(word.isEmpty())continue;
            out.add(word);
            if(out.size()==MAX_TERMS)break;
        }
        return List.copyOf(out);
    }
    /** QUESTION-mode words that contain a LIKE metacharacter; they are required literally. */
    static List<String> literalTokens(String query) {
        return keywordTerms(query).stream().filter(word->word.indexOf('%')>=0||word.indexOf('_')>=0||word.indexOf('\\')>=0).toList();
    }
    /** {@code %literal%} with the escape character, %, and _ escaped (ESCAPE '\'). */
    static String likePattern(String literal) {
        var pattern=new StringBuilder("%");
        for(char c:literal.toCharArray()) {
            if(c=='\\'||c=='%'||c=='_')pattern.append('\\');
            pattern.append(c);
        }
        return pattern.append('%').toString();
    }

    /** The statement for one search, or null when the query has nothing to look for (an empty list). */
    static Plan plan(String videoId,long version,String query,Mode mode) {
        if(meaningfulLength(query)<2)return null;
        if(mode==Mode.KEYWORD) {
            var terms=keywordTerms(query);
            var sql=new StringBuilder(COLUMNS).append(SOURCE);
            var args=new ArrayList<Object>(List.of(videoId,version));
            for(String term:terms){sql.append(" AND ").append(LIKE);args.add(likePattern(term));}
            sql.append(" ORDER BY start_ms,id LIMIT ").append(LIMIT);
            return new Plan(sql.toString(),List.copyOf(args),terms);
        }
        var literals=literalTokens(query);
        var scored=new ArrayList<String>(questionGrams(query));
        for(String literal:literals){if(!scored.contains(literal))scored.add(literal);}
        if(scored.isEmpty())return null;
        var sql=new StringBuilder(COLUMNS).append(",(")
                .append(String.join("+",Collections.nCopies(scored.size(),"("+LIKE+")"))).append(") AS score").append(SOURCE);
        var args=new ArrayList<Object>();
        for(String term:scored)args.add(likePattern(term));
        args.add(videoId);args.add(version);
        for(String literal:literals){sql.append(" AND ").append(LIKE);args.add(likePattern(literal));}
        sql.append(" HAVING score>0 ORDER BY score DESC,start_ms,id LIMIT ").append(LIMIT);
        var anchors=new ArrayList<String>(literals);
        for(String term:scored){if(!anchors.contains(term))anchors.add(term);}
        return new Plan(sql.toString(),List.copyOf(args),List.copyOf(anchors));
    }

    /** At most {@link #SNIPPET_CHARS} code points around the earliest anchor; "…" marks a cut (and counts). */
    static String snippet(String text,List<String> anchors) {
        int[] points=text.codePoints().toArray();
        if(points.length<=SNIPPET_CHARS)return text;
        int at=earliest(points,anchors);
        int start=at<0?0:Math.max(0,at-SNIPPET_CHARS/3);
        int end=Math.min(points.length,start+SNIPPET_CHARS);
        start=Math.max(0,end-SNIPPET_CHARS);
        var out=new StringBuilder();
        if(start>0){out.append('…');start++;}
        boolean cut=end<points.length;
        if(cut)end--;
        out.append(new String(points,start,end-start));
        if(cut)out.append('…');
        return out.toString();
    }
    /** Earliest code-point index where an anchor occurs, comparing per character after normalisation; -1 if none. */
    private static int earliest(int[] points,List<String> anchors) {
        int[] folded=new int[points.length];
        for(int index=0;index<points.length;index++) {
            String one=normalize(new String(points,index,1));
            folded[index]=one.isEmpty()?points[index]:one.codePointAt(0);
        }
        int best=-1;
        for(String anchor:anchors) {
            int[] needle=anchor.codePoints().toArray();
            if(needle.length==0)continue;
            for(int index=0;index+needle.length<=folded.length&&(best<0||index<best);index++) {
                int offset=0;
                while(offset<needle.length&&folded[index+offset]==needle[offset])offset++;
                if(offset==needle.length){best=index;break;}
            }
        }
        return best;
    }
}
