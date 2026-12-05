package com.api.tqt.ws.service;

import org.springframework.data.redis.core.script.RedisScript;

import java.util.List;

/**
 * 대기열 상태 전이를 Redis 안에서 한 번에 처리하는 Lua 스크립트 모음.
 * 명령을 따로 보내면 그 사이에 스케줄러나 다른 요청이 끼어들어
 * "대기열에서는 빠졌는데 입장 허용은 없는" 같은 중간 상태가 보이거나, 이탈한 사람이 입장 허용될 수 있다.
 *
 * <p>토큰 키(token:{토큰})는 스크립트 안에서 접두사로 조합한다. 단일 Redis(Upstash 포함) 기준이고,
 * Redis Cluster로 옮기려면 키 설계(해시 태그)부터 바꿔야 한다.
 */
public final class QueueLuaScripts {

    private QueueLuaScripts() {
    }

    /**
     * 새 대기열 ID 등록. 점수는 등록 시각이 아니라 INCR 시퀀스라서 Redis에 도착한 순서가 곧 순번이다.
     * 시퀀스 키가 없으면(첫 배포 · FLUSH 뒤) 대기열 맨 뒤 점수에서 이어 간다.
     * 예전 코드가 넣은 밀리초 시각 점수보다 새로 온 사람이 앞에 끼어들지 않게 하려는 것이다.
     * KEYS[1]=대기열(ZSET), KEYS[2]=시퀀스 / ARGV[1]=대기열 ID
     * 반환: 0부터 시작하는 순번
     */
    public static final RedisScript<Long> REGISTER = RedisScript.of("""
            if redis.call('EXISTS', KEYS[2]) == 0 then
              local last = redis.call('ZRANGE', KEYS[1], -1, -1, 'WITHSCORES')
              if last[2] then
                redis.call('SET', KEYS[2], string.format('%d', math.floor(tonumber(last[2]))))
              end
            end
            local seq = redis.call('INCR', KEYS[2])
            redis.call('ZADD', KEYS[1], seq, ARGV[1])
            return redis.call('ZRANK', KEYS[1], ARGV[1])
            """, Long.class);

    /**
     * 상태 조회. 입장 허용 키와 순번을 한 번에 읽어서, 그 사이에 입장 처리가 끼어 NOT_FOUND로 보이는 틈을 없앤다.
     * KEYS[1]=입장 허용 키(값이 토큰), KEYS[2]=대기열 / ARGV[1]=대기열 ID
     * 반환: {"ALLOWED", 토큰} | {"WAITING", 순번} | {"NOT_FOUND"}
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public static final RedisScript<List<String>> STATUS = (RedisScript) RedisScript.of("""
            local token = redis.call('GET', KEYS[1])
            if token then
              return {'ALLOWED', token}
            end
            local rank = redis.call('ZRANK', KEYS[2], ARGV[1])
            if rank then
              return {'WAITING', tostring(rank)}
            end
            return {'NOT_FOUND'}
            """, List.class);

    /**
     * 입장 허용. 대기열 앞에서 꺼내기(ZPOPMIN) · 토큰 키 · 입장 허용 키 저장을 한 스크립트로 한다.
     * 두 키를 같은 스크립트에서 같은 TTL로 저장해서 만료 시각도 같다(Redis 7부터 스크립트 안에서는 시간이 멈춘다).
     * 토큰은 Lua에 안전한 난수가 없어서 Java가 UUID로 만들어 넘긴다. 꺼낸 인원만큼 앞에서부터 쓴다.
     * KEYS[1]=대기열 / ARGV[1]=입장 허용 키 접두사, ARGV[2]=토큰 키 접두사, ARGV[3]=TTL(ms), ARGV[4..]=토큰 후보
     * 반환: 입장 허용한 인원
     */
    public static final RedisScript<Long> ADMIT = RedisScript.of("""
            local popped = redis.call('ZPOPMIN', KEYS[1], #ARGV - 3)
            local admitted = 0
            for i = 1, #popped, 2 do
              admitted = admitted + 1
              local userId = popped[i]
              local token = ARGV[3 + admitted]
              redis.call('SET', ARGV[2] .. token, userId, 'PX', ARGV[3])
              redis.call('SET', ARGV[1] .. userId, token, 'PX', ARGV[3])
            end
            return admitted
            """, Long.class);

    /**
     * 이탈. 대기열에서 빼고, 입장 허용됐으면 허용 키와 토큰 키도 지운다. 입장 처리와 겹쳐도 둘 중 하나가 먼저 끝난다.
     * KEYS[1]=대기열, KEYS[2]=입장 허용 키 / ARGV[1]=대기열 ID, ARGV[2]=토큰 키 접두사
     * 반환: 무언가 지웠으면 1, 아니면 0
     */
    public static final RedisScript<Long> LEAVE = RedisScript.of("""
            local removed = redis.call('ZREM', KEYS[1], ARGV[1])
            local token = redis.call('GET', KEYS[2])
            if token then
              redis.call('DEL', KEYS[2], ARGV[2] .. token)
              removed = 1
            end
            return removed
            """, Long.class);
}
