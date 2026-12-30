package dev.pitayaflow.backend;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.BiPredicate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
final class IdentityService {
    static final int MAX_FAILURES = 8;
    static final int MAX_IP_FAILURES = 30;
    static final int MAX_REGISTER_ATTEMPTS = 12;
    static final long FAILURE_WINDOW_SECONDS = 600;
    static final int MAX_PASSWORD_CHARS = 128;
    static final RedisScript<Long> FAILURE_SCRIPT = new DefaultRedisScript<>(
            "local n = redis.call('INCR', KEYS[1]) "
                    + "if n == 1 or redis.call('TTL', KEYS[1]) < 0 then redis.call('EXPIRE', KEYS[1], ARGV[1]) end "
                    + "return n", Long.class);
    /** Single-RTT read-only Lua script resolving session token and user epoch together. */
    static final RedisScript<String> SESSION_RESOLVE_SCRIPT = new DefaultRedisScript<>(
            "local s = redis.call('GET', KEYS[1]) "
                    + "if not s then return '__MISS__' end "
                    + "local sep = string.find(s, ':', 1, true) "
                    + "local uid = sep and string.sub(s, 1, sep - 1) or s "
                    + "local e = redis.call('GET', ARGV[1] .. uid) "
                    + "return s .. '\\n' .. (e or '__NO_EPOCH__')", String.class);
    /** Writes an epoch only when it advances and never clears a higher disabled fence. */
    static final RedisScript<Long> EPOCH_WRITE_SCRIPT = new DefaultRedisScript<>(
            "local next = tonumber(ARGV[1]) "
                    + "if not next then return 0 end "
                    + "local current = redis.call('GET', KEYS[1]) "
                    + "if current then "
                    + "  local disabled = string.match(current, '^DISABLED:(%d+)$') "
                    + "  if disabled and tonumber(disabled) >= next then return 0 end "
                    + "  local numeric = tonumber(current) "
                    + "  if numeric and numeric >= next then return 0 end "
                    + "end "
                    + "redis.call('SET', KEYS[1], ARGV[1], 'EX', ARGV[2]) "
                    + "return 1", Long.class);
    static final RedisScript<Long> DISABLED_EPOCH_WRITE_SCRIPT = new DefaultRedisScript<>(
            "local next = tonumber(ARGV[1]) "
                    + "if not next then return 0 end "
                    + "local current = redis.call('GET', KEYS[1]) "
                    + "local disabled = current and string.match(current, '^DISABLED:(%d+)$') "
                    + "if disabled and tonumber(disabled) >= next then return 0 end "
                    + "local numeric = current and tonumber(current) "
                    + "if numeric and numeric >= next then return 0 end "
                    + "redis.call('SET', KEYS[1], 'DISABLED:' .. ARGV[1], 'EX', ARGV[2]) "
                    + "return 1", Long.class);
    private static final Duration SESSION_TTL = Duration.ofHours(24);
    private static final Duration EPOCH_TTL = Duration.ofHours(25);
    private final JdbcTemplate db;
    private final StringRedisTemplate redis;
    private final String bootstrapToken;
    private final BiPredicate<String, String> passwords;
    private final String decoyHash;
    private final SecureRandom random = new SecureRandom();
    private final String registrationMode;
    private final boolean allowPlaceholder;
    @Nullable private final TransactionTemplate tx;

    @Autowired
    IdentityService(JdbcTemplate db, StringRedisTemplate redis, @Value("${pf.bootstrap-token:}") String bootstrapToken,
            @Value("${pf.auth.registration-mode:OPEN}") String registrationMode,
            @Value("${pf.bootstrap.allow-placeholder:false}") boolean allowPlaceholder,
            @Nullable TransactionTemplate tx) {
        this(db, redis, bootstrapToken, PasswordCodec::matches, registrationMode, allowPlaceholder, tx);
    }
    IdentityService(JdbcTemplate db, StringRedisTemplate redis, String bootstrapToken, BiPredicate<String, String> passwords) {
        this(db, redis, bootstrapToken, passwords, "OPEN", false, null);
    }
    IdentityService(JdbcTemplate db, StringRedisTemplate redis, String bootstrapToken, BiPredicate<String, String> passwords, String registrationMode) {
        this(db, redis, bootstrapToken, passwords, registrationMode, false, null);
    }
    IdentityService(JdbcTemplate db, StringRedisTemplate redis, String bootstrapToken, String registrationMode,
            @Nullable TransactionTemplate tx) {
        this(db, redis, bootstrapToken, PasswordCodec::matches, registrationMode, false, tx);
    }
    private IdentityService(JdbcTemplate db, StringRedisTemplate redis, String bootstrapToken, BiPredicate<String, String> passwords,
            String registrationMode, boolean allowPlaceholder, @Nullable TransactionTemplate tx) {
        this.db=db; this.redis=redis; this.bootstrapToken=bootstrapToken==null?"":bootstrapToken; this.passwords=passwords;
        this.registrationMode=normalizeMode(registrationMode); this.allowPlaceholder=allowPlaceholder; this.tx=tx;
        byte[] decoy=new byte[24]; random.nextBytes(decoy); this.decoyHash=PasswordCodec.hash(Base64.getEncoder().encodeToString(decoy));
    }
    static String normalizeMode(String value) {
        String normalized=value==null?"":value.trim().toUpperCase(Locale.ROOT);
        return switch(normalized){case "OPEN","INVITE","ADMIN_ONLY"->normalized;default->"ADMIN_ONLY";};
    }
    static String failureKey(String username){return "pf:login-fail:"+username.toLowerCase(Locale.ROOT);}
    static String failureKey(String clientIp,String username){return "pf:login-fail:ip-user:"+hashIp(clientIp)+":"+username.toLowerCase(Locale.ROOT);}
    static String ipFailureKey(String clientIp){return "pf:login-fail:ip:"+hashIp(clientIp);}
    static String registerIpKey(String clientIp){return "pf:register-ip:"+hashIp(clientIp);}
    private static String hashIp(String clientIp){
        try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest((clientIp==null?"local":clientIp).getBytes(StandardCharsets.UTF_8)));}
        catch(Exception error){throw new IllegalStateException(error);}
    }
    synchronized void bootstrap(String supplied,String username,String password){
        if (bootstrapToken.length() < 32 || supplied == null || isWeakBootstrapToken(bootstrapToken)
                || (!allowPlaceholder && isBootstrapPlaceholder(bootstrapToken))
                || !MessageDigest.isEqual(supplied.getBytes(StandardCharsets.UTF_8), bootstrapToken.getBytes(StandardCharsets.UTF_8))) {
            throw ApiError.unauthorized();
        }
        Integer admins = db.queryForObject("SELECT COUNT(*) FROM pf_user WHERE role='ADMIN'", Integer.class);
        if (admins != null && admins != 0) throw ApiError.conflict("already initialized");
        create(username,password,"ADMIN");
    }

    private static boolean isBootstrapPlaceholder(String token) {
        return "replace-with-a-local-bootstrap-token-of-32-chars".equals(token);
    }

    private static boolean isWeakBootstrapToken(String token) {
        return token.isEmpty() || token.chars().allMatch(ch -> ch == token.charAt(0));
    }
    void create(String username,String password,String role){create(username,password,role,null);}
    private void create(String username,String password,String role,@Nullable String displayName){
        validateCredentials(username,password);
        try{db.update("INSERT INTO pf_user(username,password_hash,role,display_name) VALUES(?,?,?,?)",username,PasswordCodec.hash(password),role,displayName);}
        catch(DuplicateKeyException error){throw ApiError.conflict("username exists");}
    }
    Map<String,Object> config(){
        Integer admins=db.queryForObject("SELECT COUNT(*) FROM pf_user WHERE role='ADMIN'",Integer.class);
        return Map.of("registration_mode",registrationMode,"invite_required","INVITE".equals(registrationMode),"has_admin",admins!=null&&admins>0);
    }
    private record RegisteredUser(long id, @Nullable String displayName) {}
    Map<String,Object> register(String username,String password,@Nullable String displayName,@Nullable String inviteCode){
        return register(username,password,displayName,inviteCode,"local");
    }
    Map<String,Object> register(String username,String password,@Nullable String displayName,@Nullable String inviteCode,String clientIp){
        if("ADMIN_ONLY".equals(registrationMode))throw ApiError.forbidden("REGISTRATION_DISABLED");
        boolean trackIp=clientIp!=null&&!"local".equals(clientIp);
        String regKey=trackIp?registerIpKey(clientIp):null;
        if(regKey!=null&&atLimit(regKey,MAX_REGISTER_ATTEMPTS))throw new ApiError(HttpStatus.TOO_MANY_REQUESTS,"too many attempts");
        if(regKey!=null)recordRateAttempt(regKey);
        validateCredentials(username,password);
        String digest=inviteCode==null?null:sha256(inviteCode);
        // Pre-validate invite existence BEFORE CPU-heavy PBKDF2 hashing to block unauthenticated CPU DoS and invite brute-force.
        if("INVITE".equals(registrationMode)){
            if(digest==null||db.queryForObject("SELECT COUNT(*) FROM pf_invite_code WHERE code_sha256=? AND revoked_at IS NULL AND (expires_at IS NULL OR expires_at>NOW(3)) AND used_count<max_uses",Integer.class,digest)!=1){
                throw ApiError.forbidden("INVALID_INVITE_CODE");
            }
        }
        String clean=cleanDisplayName(displayName);
        // Compute PBKDF2 hash BEFORE taking the invite-code row lock so CPU hashing never serializes concurrent signups.
        String passwordHash=PasswordCodec.hash(password);
        RegisteredUser created=inTransaction(()->{
            if("INVITE".equals(registrationMode)&&(digest==null||db.update("UPDATE pf_invite_code SET used_count=used_count+1 WHERE code_sha256=? AND revoked_at IS NULL AND (expires_at IS NULL OR expires_at>NOW(3)) AND used_count<max_uses",digest)!=1))throw ApiError.forbidden("INVALID_INVITE_CODE");
            try{db.update("INSERT INTO pf_user(username,password_hash,role,display_name) VALUES(?,?, 'USER', ?)",username,passwordHash,clean);}
            catch(DuplicateKeyException error){throw ApiError.conflict("username exists");}
            long id=db.queryForObject("SELECT id FROM pf_user WHERE username=?",Long.class,username);
            return new RegisteredUser(id,clean);
        });
        return issueSession(created.id(),username,created.displayName(),"USER",1L);
    }
    Map<String,Object> changePassword(long userId,String currentPassword,String newPassword,String currentToken){
        if(currentPassword==null||currentPassword.length()>MAX_PASSWORD_CHARS||newPassword==null||newPassword.length()<12||newPassword.length()>MAX_PASSWORD_CHARS)throw ApiError.bad("invalid username or password");
        var rows=db.queryForList("SELECT password_hash,disabled_at FROM pf_user WHERE id=?",userId);
        if(rows.size()!=1||rows.getFirst().get("disabled_at")!=null)throw ApiError.unauthorized();
        if(!passwords.test(currentPassword,String.valueOf(rows.getFirst().get("password_hash"))))throw ApiError.unauthorized();
        String nextHash=PasswordCodec.hash(newPassword);
        inTransaction(()->{
            db.update("UPDATE pf_user SET password_hash=?,token_epoch=token_epoch+1 WHERE id=?",nextHash,userId);
            long epoch=db.queryForObject("SELECT token_epoch FROM pf_user WHERE id=?",Long.class,userId);
            safeRedisSet(epochKey(userId),Long.toString(epoch),EPOCH_TTL.toSeconds());
            return null;
        });
        logout(currentToken);
        return Map.of("status","password_changed");
    }
    Map<String,Object> disableUser(long adminId,long targetUserId){
        requireAdmin(adminId);
        if(adminId==targetUserId)throw ApiError.bad("USER_INPUT_INVALID");
        inTransaction(()->{
            int updated=db.update("UPDATE pf_user SET disabled_at=NOW(3),token_epoch=token_epoch+1 WHERE id=? AND disabled_at IS NULL",targetUserId);
            if(updated!=1)throw ApiError.missing();
            long epoch=db.queryForObject("SELECT token_epoch FROM pf_user WHERE id=?",Long.class,targetUserId);
            safeRedisSet(epochKey(targetUserId),"DISABLED:"+epoch,EPOCH_TTL.toSeconds());
            return null;
        });
        return Map.of("status","disabled","user_id",targetUserId);
    }
    Map<String,Object> updateRole(long adminId,long targetUserId,String rawRole){
        requireAdmin(adminId);
        String nextRole=rawRole==null?"":rawRole.trim().toUpperCase(Locale.ROOT);
        if(!"ADMIN".equals(nextRole)&&!"USER".equals(nextRole))throw ApiError.bad("INVALID_ROLE");
        if(adminId==targetUserId&&!"ADMIN".equals(nextRole))throw ApiError.bad("CANNOT_DEMOTE_SELF");
        return inTransaction(()->{
            var rows=db.queryForList("SELECT id,username,role,disabled_at FROM pf_user WHERE id=? FOR UPDATE",targetUserId);
            if(rows.size()!=1||rows.getFirst().get("disabled_at")!=null)throw ApiError.missing();
            String currentRole=String.valueOf(rows.getFirst().get("role"));
            if("ADMIN".equals(currentRole)&&!"ADMIN".equals(nextRole)){
                Integer activeAdmins=db.queryForObject("SELECT COUNT(*) FROM pf_user WHERE role='ADMIN' AND disabled_at IS NULL",Integer.class);
                if(activeAdmins==null||activeAdmins<=1)throw ApiError.conflict("LAST_ADMIN_PROTECTED");
            }
            if(!currentRole.equals(nextRole)){
                db.update("UPDATE pf_user SET role=?,token_epoch=token_epoch+1 WHERE id=?",nextRole,targetUserId);
                Long epoch=db.queryForObject("SELECT token_epoch FROM pf_user WHERE id=?",Long.class,targetUserId);
                if(epoch!=null)safeRedisSet(epochKey(targetUserId),Long.toString(epoch),EPOCH_TTL.toSeconds());
            }
            return Map.of("user_id",targetUserId,"username",rows.getFirst().get("username"),"role",nextRole,"status","updated");
        });
    }
    List<Map<String,Object>> listUsers(long adminId){
        requireAdmin(adminId);
        return db.queryForList("SELECT id AS user_id,username,COALESCE(display_name,'') AS display_name,role,disabled_at IS NOT NULL AS disabled,created_at FROM pf_user ORDER BY id ASC LIMIT 200");
    }
    Map<String,Object> login(String username,String password){return login(username,password,"local");}
    Map<String,Object> login(String username,String password,String clientIp){
        if(username==null||!username.matches("[A-Za-z0-9_]{3,32}")||password==null||password.length()>MAX_PASSWORD_CHARS)throw ApiError.unauthorized();
        boolean legacy=clientIp==null||"local".equals(clientIp); String userKey=legacy?failureKey(username):failureKey(clientIp,username); String sourceKey=legacy?null:ipFailureKey(clientIp);
        if(atLimit(userKey,MAX_FAILURES)||(sourceKey!=null&&atLimit(sourceKey,MAX_IP_FAILURES)))throw new ApiError(HttpStatus.TOO_MANY_REQUESTS,"too many attempts");
        var users=db.queryForList("SELECT id,password_hash,role,display_name,token_epoch,disabled_at FROM pf_user WHERE username=?",username);
        String stored=users.size()==1?String.valueOf(users.getFirst().get("password_hash")):decoyHash; boolean matched=passwords.test(password,stored);
        if(users.size()!=1||!matched){recordRateAttempt(userKey);if(sourceKey!=null)recordRateAttempt(sourceKey);throw ApiError.unauthorized();}
        if(users.getFirst().get("disabled_at")!=null)throw ApiError.unauthorized(); safeRedisDelete(userKey); long id=((Number)users.getFirst().get("id")).longValue(); long epoch=number(users.getFirst().get("token_epoch"),1L);
        String display=users.getFirst().get("display_name")==null?null:String.valueOf(users.getFirst().get("display_name")); return issueSession(id,username,display,String.valueOf(users.getFirst().get("role")),epoch);
    }
    Map<String,Object> me(long userId){
        List<Map<String,Object>> rows;
        try {
            rows=db.queryForList("SELECT username,display_name,role,COALESCE(bio,'') AS bio,COALESCE(memory_enabled,1) AS memory_enabled FROM pf_user WHERE id=? AND disabled_at IS NULL",userId);
        } catch (DataAccessException legacySchema) {
            rows=db.queryForList("SELECT username,display_name,role FROM pf_user WHERE id=? AND disabled_at IS NULL",userId);
        }
        if(rows.size()!=1)throw ApiError.unauthorized(); var row=rows.getFirst();
        Integer published=db.queryForObject("SELECT COUNT(*) FROM pf_public_video WHERE owner_id=? AND status='PUBLISHED'",Integer.class,userId);
        Object rawMem = row.get("memory_enabled");
        boolean memoryEnabled = rawMem == null || (rawMem instanceof Boolean b ? b : (rawMem instanceof Number n ? n.intValue() != 0 : !"0".equals(String.valueOf(rawMem))));
        var out = new java.util.LinkedHashMap<String,Object>();
        out.put("user_id",userId);
        out.put("username",row.get("username"));
        out.put("display_name",row.get("display_name")==null?"":row.get("display_name"));
        out.put("role",row.get("role"));
        out.put("bio",row.get("bio")==null?"":row.get("bio"));
        out.put("memory_enabled",memoryEnabled);
        out.put("has_published_videos",published!=null&&published>0);
        return out;
    }
    void logout(String token){if(token!=null&&!token.isBlank())safeRedisDelete(key(token));}
    void logoutAll(long userId,String token){
        inTransaction(()->{
            db.update("UPDATE pf_user SET token_epoch=token_epoch+1 WHERE id=?",userId);
            long epoch=db.queryForObject("SELECT token_epoch FROM pf_user WHERE id=?",Long.class,userId);
            safeRedisSet(epochKey(userId),Long.toString(epoch),EPOCH_TTL.toSeconds());
            return null;
        });
        logout(token);
    }
    long resolve(String authorization){
        if(authorization==null||!authorization.startsWith("Bearer "))throw ApiError.unauthorized(); String token=authorization.substring(7).trim(); if(token.length()<32||token.length()>200)throw ApiError.unauthorized();
        String sessionKey=key(token);
        String value;
        String cached;
        String combined;
        try {
            combined=safeRedisResolve(sessionKey);
        } catch (ApiError unavailable) {
            if (!HttpStatus.SERVICE_UNAVAILABLE.equals(unavailable.getStatusCode())) throw unavailable;
            // A Redis read failure must never trust an old epoch. Retry only the session lookup,
            // then force the epoch decision through MySQL. If the session itself is unavailable, deny.
            try {
                value=redis.opsForValue().get(sessionKey);
            } catch (DataAccessException redisFailure) {
                throw ApiError.unauthorized();
            }
            if (value==null) throw ApiError.unauthorized();
            cached=null;
            return resolveAgainstDatabase(value, token);
        }
        if(combined!=null){
            if("__MISS__".equals(combined))throw ApiError.unauthorized();
            int nl=combined.indexOf('\n');
            value=nl>=0?combined.substring(0,nl):combined;
            String rawEpoch=nl>=0?combined.substring(nl+1):"__NO_EPOCH__";
            cached="__NO_EPOCH__".equals(rawEpoch)?null:rawEpoch;
        } else {
            value=safeRedisGet(sessionKey); if(value==null)throw ApiError.unauthorized();
            cached=null;
        }
        String[] parts=value.split(":",2); long userId; long tokenEpoch;
        try{userId=Long.parseLong(parts[0]);tokenEpoch=parts.length==2?Long.parseLong(parts[1]):1L;}catch(NumberFormatException error){throw ApiError.unauthorized();}
        if(combined==null){
            try {
                cached=safeRedisGet(epochKey(userId));
            } catch (ApiError unavailable) {
                if (!HttpStatus.SERVICE_UNAVAILABLE.equals(unavailable.getStatusCode())) throw unavailable;
                return resolveAgainstDatabase(value, token);
            }
        }
        if (cached != null && ("DISABLED".equals(cached) || cached.startsWith("DISABLED:"))) {
            Long disabledEpoch = parseDisabledEpoch(cached);
            if (disabledEpoch != null && disabledEpoch >= tokenEpoch) throw ApiError.unauthorized();
            cached = null;
        }
        long current;
        if(cached!=null){
            try{current=Long.parseLong(cached);}
            catch(NumberFormatException bad){current=loadEpochFromDatabase(userId);}
        } else {
            var rows=db.queryForList("SELECT token_epoch,disabled_at FROM pf_user WHERE id=?",userId);
            if(rows.size()!=1||rows.getFirst().get("disabled_at")!=null){
                try {
                    safeRedisSet(epochKey(userId),"DISABLED",EPOCH_TTL.toSeconds());
                } catch (ApiError ignored) {
                    // Redis repair is best effort after the primary disabled decision.
                }
                throw ApiError.unauthorized();
            }
            current=number(rows.getFirst().get("token_epoch"),1L);
            safeRedisSet(epochKey(userId),Long.toString(current),EPOCH_TTL.toSeconds());
        }
        if(tokenEpoch<current)throw ApiError.unauthorized(); return userId;
    }
    private long resolveAgainstDatabase(String value, String token) {
        String[] parts=value.split(":",2);
        if (parts.length < 1) throw ApiError.unauthorized();
        long userId;
        long tokenEpoch;
        try {
            userId=Long.parseLong(parts[0]);
            tokenEpoch=parts.length > 1 ? Long.parseLong(parts[1]) : 1L;
        } catch (NumberFormatException invalid) {
            throw ApiError.unauthorized();
        }
        long current=loadEpochFromDatabase(userId);
        if (tokenEpoch < current) throw ApiError.unauthorized();
        return userId;
    }
    void requireAdmin(long userId){var roles=db.queryForList("SELECT role FROM pf_user WHERE id=?",String.class,userId);if(roles.size()!=1||!roles.getFirst().equals("ADMIN"))throw ApiError.missing();}
    Map<String,Object> createInvite(long adminId,int maxUses,@Nullable java.time.Instant expiresAt){
        requireAdmin(adminId);if(maxUses<1||maxUses>10000)throw ApiError.bad("USER_INPUT_INVALID");byte[] bytes=new byte[24];random.nextBytes(bytes);String code=Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        db.update("INSERT INTO pf_invite_code(code_sha256,created_by,max_uses,expires_at) VALUES(?,?,?,?)",sha256(code),adminId,maxUses,expiresAt==null?null:java.sql.Timestamp.from(expiresAt));
        return Map.of("invite_code",code,"max_uses",maxUses,"expires_at",expiresAt==null?"":expiresAt.toString());
    }
    private Map<String,Object> issueSession(long id,String username,@Nullable String displayName,String role,long epoch){
        byte[] bytes=new byte[32];random.nextBytes(bytes);String token=Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);safeRedisSet(key(token),id+":"+epoch,SESSION_TTL.toSeconds());safeRedisSet(epochKey(id),Long.toString(epoch),EPOCH_TTL.toSeconds());
        return Map.of("token",token,"user_id",id,"username",username,"display_name",displayName==null?"":displayName,"role",role);
    }
    private boolean atLimit(String key,int limit){String value=safeRedisGet(key);return value!=null&&Integer.parseInt(value)>=limit;}
    private void recordRateAttempt(String key){
        try{redis.execute(FAILURE_SCRIPT,List.of(key),Long.toString(FAILURE_WINDOW_SECONDS));}
        catch(DataAccessException error){throw ApiError.serviceUnavailable("SERVICE_UNAVAILABLE");}
    }
    @Nullable private String safeRedisResolve(String sessionKey){
        try{return redis.execute(SESSION_RESOLVE_SCRIPT,List.of(sessionKey),"pf:user-epoch:");}
        catch(AssertionError unsupportedScript){return null;}
        catch(DataAccessException error){throw ApiError.serviceUnavailable("SERVICE_UNAVAILABLE");}
    }
    @Nullable private String safeRedisGet(String key){
        try{return redis.opsForValue().get(key);}
        catch(DataAccessException error){throw ApiError.serviceUnavailable("SERVICE_UNAVAILABLE");}
    }
    private void safeRedisSet(String key,String val,long ttlSeconds){
        if (key.startsWith("pf:user-epoch:")) {
            long userId;
            try { userId = Long.parseLong(key.substring("pf:user-epoch:".length())); }
            catch (NumberFormatException invalidKey) { throw ApiError.unauthorized(); }
            Long epoch = parseDisabledEpoch(val);
            if ("DISABLED".equals(val) || epoch != null) {
                safeRedisWriteDisabledEpoch(userId, epoch == null ? loadTokenEpochFromDatabase(userId) : epoch);
            } else {
                try { safeRedisWriteEpoch(userId, Long.parseLong(val)); }
                catch (NumberFormatException invalidEpoch) { throw ApiError.unauthorized(); }
            }
            return;
        }
        try{redis.opsForValue().set(key,val,ttlSeconds,TimeUnit.SECONDS);}
        catch(DataAccessException error){throw ApiError.serviceUnavailable("SERVICE_UNAVAILABLE");}
    }

    private void safeRedisWriteEpoch(long userId, long epoch) {
        try {
            redis.execute(EPOCH_WRITE_SCRIPT, List.of(epochKey(userId)), Long.toString(epoch),
                    Long.toString(EPOCH_TTL.toSeconds()));
        } catch (AssertionError unsupportedScriptDouble) {
            monotonicFallbackWrite(userId, Long.toString(epoch));
        } catch (DataAccessException error) {
            throw ApiError.serviceUnavailable("SERVICE_UNAVAILABLE");
        }
    }

    private void safeRedisWriteDisabledEpoch(long userId, long epoch) {
        try {
            redis.execute(DISABLED_EPOCH_WRITE_SCRIPT, List.of(epochKey(userId)), Long.toString(epoch),
                    Long.toString(EPOCH_TTL.toSeconds()));
        } catch (AssertionError unsupportedScriptDouble) {
            monotonicFallbackWrite(userId, "DISABLED:" + epoch);
        } catch (DataAccessException error) {
            throw ApiError.serviceUnavailable("SERVICE_UNAVAILABLE");
        }
    }

    private long loadEpochFromDatabase(long userId) {
        List<Map<String, Object>> rows = db.queryForList(
                "SELECT token_epoch,disabled_at FROM pf_user WHERE id=?", userId);
        if (rows.size() != 1 || rows.getFirst().get("disabled_at") != null) {
            throw ApiError.unauthorized();
        }
        return number(rows.getFirst().get("token_epoch"), 1L);
    }
    private long loadTokenEpochFromDatabase(long userId) {
        Long epoch=db.queryForObject("SELECT token_epoch FROM pf_user WHERE id=?",Long.class,userId);
        if (epoch==null) throw ApiError.unauthorized();
        return epoch;
    }
    private void monotonicFallbackWrite(long userId, String nextValue) {
        try {
            String current=redis.opsForValue().get(epochKey(userId));
            Long currentEpoch=parseEpochValue(current);
            Long nextEpoch=parseEpochValue(nextValue);
            if (nextEpoch==null || (currentEpoch!=null && currentEpoch>=nextEpoch)) return;
            redis.opsForValue().set(epochKey(userId),nextValue,EPOCH_TTL.toSeconds(),TimeUnit.SECONDS);
        } catch (DataAccessException error) {
            throw ApiError.serviceUnavailable("SERVICE_UNAVAILABLE");
        }
    }
    @Nullable
    private static Long parseEpochValue(@Nullable String value) {
        if (value==null) return null;
        String raw=value.startsWith("DISABLED:") ? value.substring(9) : value;
        try { return Long.parseLong(raw); }
        catch (NumberFormatException invalid) { return null; }
    }

    @Nullable
    private static Long parseDisabledEpoch(@Nullable String value) {
        if (value == null || !value.startsWith("DISABLED:")) return null;
        try { return Long.parseLong(value.substring(9)); }
        catch (NumberFormatException invalid) { return null; }
    }
    private void safeRedisDelete(String key){
        try{redis.delete(key);}
        catch(DataAccessException error){throw ApiError.serviceUnavailable("SERVICE_UNAVAILABLE");}
    }
    private <T>T inTransaction(java.util.function.Supplier<T> action){return tx==null?action.get():tx.execute(status->action.get());}
    private static void validateCredentials(String username,String password){if(username==null||!username.matches("[A-Za-z0-9_]{3,32}")||password==null||password.length()<12||password.length()>MAX_PASSWORD_CHARS)throw ApiError.bad("invalid username or password");}
    private static String cleanDisplayName(String value){if(value==null||value.isBlank())return null;String clean=value.trim();if(clean.length()>64||clean.codePoints().anyMatch(Character::isISOControl))throw ApiError.bad("USER_INPUT_INVALID");return clean;}
    private static long number(Object value,long fallback){return value instanceof Number n?n.longValue():fallback;}
    private static String sha256(String value){try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));}catch(Exception error){throw new IllegalStateException(error);}}
    private static String epochKey(long userId){return "pf:user-epoch:"+userId;}
    private String key(String token){return "pf:session:"+sha256(token);}
}
