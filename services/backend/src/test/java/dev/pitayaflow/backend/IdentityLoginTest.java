package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiPredicate;
import org.junit.jupiter.api.Test;
import org.mockito.invocation.InvocationOnMock;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import org.springframework.jdbc.core.JdbcTemplate;

/**
 * PF-LV-M1 A (M1–M4). CI has no Redis, so Redis is an in-memory fake: values, TTLs and a call log. The
 * failure script is emulated with the same rule the Lua text states (INCR; EXPIRE when the count is 1 or
 * the key has no TTL); {@link #theScriptTextStatesTheRuleTheFakeEmulates} pins that text, and the real
 * Redis smoke in the report runs the script itself.
 *
 * <p>The user table answers case-insensitively, like MySQL's default collation on pf_user.username.
 */
class IdentityLoginTest {
    private static final String PASSWORD="correct-horse-battery-staple";

    /** Redis stand-in: string values, TTL seconds (absent = no TTL) and the calls made. */
    static final class FakeRedis {
        final Map<String,String> values=new HashMap<>();
        final Map<String,Long> ttl=new HashMap<>();
        final List<String> calls=new ArrayList<>();
        final StringRedisTemplate template;
        @SuppressWarnings("unchecked")
        FakeRedis() {
            ValueOperations<String,String> ops=mock(ValueOperations.class,this::value);
            template=mock(StringRedisTemplate.class,invocation->template(invocation,ops));
        }
        private Object value(InvocationOnMock invocation) {
            String name=invocation.getMethod().getName();calls.add("value."+name);
            String key=invocation.getArgument(0);
            switch(name) {
                case "get": return values.get(key);
                case "increment": {long next=Long.parseLong(values.getOrDefault(key,"0"))+1;values.put(key,Long.toString(next));return next;}
                case "set": values.put(key,invocation.getArgument(1));
                    if(invocation.getArguments().length==4)ttl.put(key,((TimeUnit)invocation.getArgument(3)).toSeconds(invocation.getArgument(2)));
                    return null;
                default: return null;
            }
        }
        private Object template(InvocationOnMock invocation,ValueOperations<String,String> ops) {
            String name=invocation.getMethod().getName();
            if(name.equals("opsForValue"))return ops;
            calls.add(name);
            switch(name) {
                case "execute": {
                    Object[] raw=invocation.getRawArguments();
                    assertSame(IdentityService.FAILURE_SCRIPT,raw[0],"only the failure script is executed");
                    String key=((List<?>)raw[1]).get(0).toString();long window=Long.parseLong(((Object[])raw[2])[0].toString());
                    long next=Long.parseLong(values.getOrDefault(key,"0"))+1;values.put(key,Long.toString(next));
                    if(next==1||!ttl.containsKey(key))ttl.put(key,window);
                    return next;
                }
                case "expire": {String key=invocation.getArgument(0);ttl.put(key,((TimeUnit)invocation.getArgument(2)).toSeconds(invocation.getArgument(1)));return true;}
                case "delete": {String key=invocation.getArgument(0);ttl.remove(key);return values.remove(key)!=null;}
                default: return null;
            }
        }
        long count(String call){return calls.stream().filter(call::equals).count();}
    }

    /** pf_user with one user "alice" that every capitalisation finds; counts the queries. */
    static final class Users {
        final AtomicInteger queries=new AtomicInteger();
        final JdbcTemplate db;
        Users(String hash){
            db=mock(JdbcTemplate.class,invocation->{
                queries.incrementAndGet();
                if(!invocation.getMethod().getName().equals("queryForList"))return null;
                Object[] args=invocation.getArguments();
                String name=String.valueOf(args[args.length-1]);
                return name.equalsIgnoreCase("alice")?List.of(Map.<String,Object>of("id",7L,"password_hash",hash,"role","USER")):List.of();
            });
        }
    }

    /** Counts hash verifications; only {@link #PASSWORD} matches, whatever the stored hash is. */
    static final class Verifier implements BiPredicate<String,String> {
        final List<String> stored=new ArrayList<>();
        @Override public boolean test(String raw,String hash){stored.add(hash);return PASSWORD.equals(raw);}
    }

    private static int status(Runnable call){
        try{call.run();return 200;}catch(ApiError error){return error.getStatusCode().value();}
    }

    @Test void m1ALeftoverCounterWithoutTtlGetsOneOnTheNextFailureInOneScriptCall() {
        var redis=new FakeRedis();var users=new Users("stored-hash");var verifier=new Verifier();
        var identity=new IdentityService(users.db,redis.template,"",verifier);
        String key=IdentityService.failureKey("alice");
        redis.values.put(key,"3"); // INCR succeeded, the process died before EXPIRE: no TTL
        assertFalse(redis.ttl.containsKey(key));
        redis.calls.clear();
        assertEquals(401,status(()->identity.login("alice","wrong-password")));
        assertEquals("4",redis.values.get(key));
        assertEquals(IdentityService.FAILURE_WINDOW_SECONDS,redis.ttl.get(key),"the next failure repairs the missing TTL");
        assertEquals(1,redis.count("execute"),"count and TTL in one script call");
        assertEquals(0,redis.count("value.increment"),"no separate INCR");
        assertEquals(0,redis.count("expire"),"no separate EXPIRE");
    }

    @Test void m1AFirstFailureStartsTheWindow() {
        var redis=new FakeRedis();var identity=new IdentityService(new Users("h").db,redis.template,"",new Verifier());
        assertEquals(401,status(()->identity.login("alice","wrong-password")));
        assertEquals("1",redis.values.get(IdentityService.failureKey("alice")));
        assertEquals(600L,redis.ttl.get(IdentityService.failureKey("alice")));
    }

    @Test void theScriptTextStatesTheRuleTheFakeEmulates() {
        String script=IdentityService.FAILURE_SCRIPT.getScriptAsString();
        assertTrue(script.contains("redis.call('INCR', KEYS[1])"),script);
        assertTrue(script.contains("if n == 1 or redis.call('TTL', KEYS[1]) < 0 then redis.call('EXPIRE', KEYS[1], ARGV[1]) end"),script);
        assertTrue(script.contains("return n"),script);
        assertEquals(Long.class,IdentityService.FAILURE_SCRIPT.getResultType());
    }

    @Test void m2AliceCapitalisationsShareOneCounterSoTheNinthAttemptIs429() {
        var redis=new FakeRedis();var identity=new IdentityService(new Users("h").db,redis.template,"",new Verifier());
        String[] names={"Alice","ALICE","alice"};
        for(int attempt=0;attempt<8;attempt++) {
            String name=names[attempt%3];
            assertEquals(401,status(()->identity.login(name,"wrong-password")),"attempt "+(attempt+1)+" as "+name);
        }
        assertEquals(429,status(()->identity.login("Alice","wrong-password")),"the 9th attempt in any case is refused");
        assertEquals(429,status(()->identity.login("alice",PASSWORD)),"even with the right password while locked");
        assertEquals("8",redis.values.get("pf:login-fail:alice"));
        assertEquals(1,redis.values.size(),"one counter key, not one per capitalisation");
    }

    @Test void m2ASuccessfulLoginClearsTheNormalisedCounter() {
        var redis=new FakeRedis();var identity=new IdentityService(new Users("h").db,redis.template,"",new Verifier());
        assertEquals(401,status(()->identity.login("ALICE","wrong-password")));
        var session=identity.login("Alice",PASSWORD);
        assertEquals(7L,session.get("user_id"));
        assertFalse(redis.values.containsKey("pf:login-fail:alice"),"the lower-cased key is deleted on success");
    }

    @Test void m3AnUnknownUserStillRunsOneHashVerification() {
        var redis=new FakeRedis();var verifier=new Verifier();var users=new Users("real-hash");
        var identity=new IdentityService(users.db,redis.template,"",verifier);
        assertEquals(401,status(()->identity.login("nobody_here","wrong-password")));
        assertEquals(1,verifier.stored.size(),"the missing user path verifies once too");
        assertTrue(verifier.stored.getFirst().startsWith("pbkdf2$"),"against a real PBKDF2 decoy hash");
        assertEquals(401,status(()->identity.login("alice","wrong-password")));
        assertEquals(2,verifier.stored.size(),"and the existing user path verifies once");
        assertEquals("real-hash",verifier.stored.get(1));
        assertEquals("1",redis.values.get(IdentityService.failureKey("nobody_here")),"an unknown user is counted like a wrong password");
    }

    @Test void m4A129CharacterPasswordIs401WithoutDatabaseRedisOrHash() {
        var redis=new FakeRedis();var verifier=new Verifier();var users=new Users("h");
        var identity=new IdentityService(users.db,redis.template,"",verifier);
        users.queries.set(0);
        assertEquals(401,status(()->identity.login("alice","x".repeat(129))));
        assertEquals(0,users.queries.get(),"no database query");
        assertTrue(redis.calls.isEmpty(),"no Redis call: "+redis.calls);
        assertTrue(verifier.stored.isEmpty(),"no PBKDF2");
        assertEquals(401,status(()->identity.login("alice","x".repeat(128))),"128 still reaches the normal path");
        assertEquals(1,verifier.stored.size());
    }
}
