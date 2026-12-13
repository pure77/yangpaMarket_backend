package com.example.yanpaMarket_backend.auction.realtime;

import com.example.yanpaMarket_backend.auction.precheck.GuardFailureLog;
import jakarta.annotation.PreDestroy;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RTopic;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.messaging.simp.SimpMessageSendingOperations;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/**
 * [무엇] 경매 실시간 메시지(입찰 갱신·경매 종료)를 "내 서버 구독자 + 다른 서버 구독자" 모두에게 보낸다.
 *
 * [왜 필요한가] STOMP SimpleBroker는 서버 메모리 안에서만 동작한다. 서버가 2대면 A에서 처리한 입찰이
 *   B에 붙은 브라우저에는 가지 않는다. Redis Pub/Sub(채널 auction:events)로 모든 서버에 중계한다.
 *
 * [흐름] (spec 4-1)
 *   broadcast(destination, payload)
 *     ① messaging.convertAndSend            ← 내 서버 구독자. Redis와 무관하게 항상 먼저·즉시 한다.
 *     ② 대기열에 넣고 즉시 리턴              ← 락 안에서 불려도 Redis를 기다리지 않는다
 *   [발행 스레드 1개] 대기열에서 꺼내 topic.publish(envelope JSON)
 *   [모든 서버의 리스너] origin == 내 서버면 무시, 아니면 convertAndSend(destination, payload)
 *
 * [왜 스레드 1개 + 동기 publish인가(순서)] publishAsync를 연속으로 부르면 연결 풀 때문에 도착 순서가 뒤바뀔 수 있다.
 *   스레드 1개가 대기열 순서대로 동기 publish하면 "넣은 순서 = 발행 순서"가 된다. 락 안에서 넣으므로
 *   대기열 순서가 곧 그 서버의 입찰 순서다.
 *
 * [왜 로컬을 먼저 보내나] Redis가 죽어도 같은 서버 구독자는 계속 받는다. 다른 서버 구독자는 프론트의
 *   마감 확인·버전 검사(spec 5장)가 화면을 회복시킨다.
 *
 * [보장하지 않는 것] 서버 간 순서. A의 bid0 중계보다 B의 bid1 로컬 전송이 먼저 도착할 수 있다 → 프론트 version 비교로 막는다.
 *   대기열이 가득 차면 새 메시지를 버리고 dropped로 센다(같은 방식으로 회복).
 *
 * [받는 쪽 순서] Redisson이 같은 채널 메시지를 리스너에 차례로 넘기는지는 테스트(한_서버에서_연속으로...)가 고정한다.
 *   깨지면 리스너가 스레드 1개 실행기를 거쳐 convertAndSend하도록 바꾼다.
 *
 * [서버 1대 모드] RedissonClient 빈이 없으면 topic=null → ①만 한다. 지금 동작과 같다.
 */
@Slf4j
@Component
public class AuctionBroadcaster {

    static final String TOPIC = "auction:events";

    private final SimpMessageSendingOperations messaging;
    private final RTopic topic;                          // null = 서버 1대 모드
    private final ObjectMapper mapper;
    private final String serverId;
    private final ThreadPoolExecutor publisher;          // topic != null일 때만 쓴다
    private final GuardFailureLog failureLog = new GuardFailureLog(
            "Redis 실시간 전파", "같은 서버 구독자에게만 전송합니다(마감 확인·버전 검사가 화면을 회복)");
    private final AtomicBoolean subscribed = new AtomicBoolean(false);

    private final AtomicLong published = new AtomicLong();
    private final AtomicLong dropped = new AtomicLong();
    private final AtomicLong publishFailures = new AtomicLong();
    private final AtomicLong relayed = new AtomicLong();

    @Autowired
    public AuctionBroadcaster(SimpMessagingTemplate messaging,
                              ObjectProvider<RedissonClient> redisson,
                              ObjectMapper mapper,
                              @Value("${app.realtime.relay.queue-capacity:1000}") int queueCapacity) {
        this(messaging, topicOf(redisson.getIfAvailable()), mapper, queueCapacity, UUID.randomUUID().toString());
    }

    /** 테스트용: 토픽과 서버 ID를 직접 넣어 "서버 2대"를 만든다. */
    AuctionBroadcaster(SimpMessageSendingOperations messaging, RTopic topic, ObjectMapper mapper,
                       int queueCapacity, String serverId) {
        this.messaging = messaging;
        this.topic = topic;
        this.mapper = mapper;
        this.serverId = serverId;
        this.publisher = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(queueCapacity),
                r -> {
                    Thread t = new Thread(r, "auction-relay-publisher");
                    t.setDaemon(true);
                    return t;
                },
                new ThreadPoolExecutor.AbortPolicy());
    }

    /** StringCodec: 평문 JSON이라 redis-cli SUBSCRIBE auction:events로 그대로 읽을 수 있다. */
    static RTopic topicOf(RedissonClient client) {
        return client == null ? null : client.getTopic(TOPIC, StringCodec.INSTANCE);
    }

    /** 절대 예외를 밖으로 던지지 않는다(②쪽 모든 예외를 삼킨다). 입찰 락 안에서 불려도 대기열에 넣고 바로 리턴한다. */
    public void broadcast(String destination, Object payload) {
        messaging.convertAndSend(destination, payload);          // ① 내 서버
        if (topic == null) {
            return;
        }
        try {                                                      // ② 다른 서버
            String json = mapper.writeValueAsString(new RelayEnvelope(serverId, destination, mapper.valueToTree(payload)));
            publisher.execute(() -> publish(json));
        } catch (RejectedExecutionException e) {
            dropped.incrementAndGet();                             // 대기열 가득 참 → 버림
        } catch (RuntimeException e) {
            publishFailures.incrementAndGet();                     // 직렬화 등 예상 못 한 실패도 입찰에 새지 않게
            failureLog.failure("serialize", e);
        }
    }

    private void publish(String json) {
        try {
            topic.publish(json);                                   // 동기: 순서 보장
            published.incrementAndGet();
            failureLog.recovered();
        } catch (RuntimeException e) {
            publishFailures.incrementAndGet();
            failureLog.failure("publish", e);
        }
    }

    /**
     * [구독] UserSummaryCacheInvalidator와 같은 패턴. 비동기로 걸고 실패하면 걸린 리스너를 떼고 30초 뒤 재시도한다.
     * 동기 addListener는 시작 시 Redis가 없으면 앱이 안 뜨므로 쓰지 않는다. 한 번 성공한 뒤 재구독은 Redisson이 맡는다.
     */
    @Scheduled(fixedDelay = 30_000)
    public void ensureSubscribed() {
        if (topic == null || !subscribed.compareAndSet(false, true)) {
            return;
        }
        topic.addListenerAsync(String.class, (channel, json) -> onRelayed(json))
                .whenComplete((id, ex) -> {
                    if (ex != null) {
                        log.warn("실시간 전파 구독 실패, 30초 뒤 재시도", ex);
                        topic.removeAllListenersAsync().whenComplete((v, ignored) -> subscribed.set(false));
                    }
                });
    }

    private void onRelayed(String json) {
        RelayEnvelope env;
        try {
            env = mapper.readValue(json, RelayEnvelope.class);
        } catch (RuntimeException e) {
            failureLog.failure("parse", e);
            return;
        }
        if (serverId.equals(env.origin())) {
            return;                                                // ①에서 이미 보냈다
        }
        try {
            messaging.convertAndSend(env.destination(), env.payload());
            relayed.incrementAndGet();
        } catch (RuntimeException e) {
            failureLog.failure("relay-send", e);
        }
    }

    public BroadcastStats stats() {
        return new BroadcastStats(published.get(), dropped.get(), publishFailures.get(), relayed.get());
    }

    @PreDestroy
    void shutdown() {
        publisher.shutdownNow();                                   // 남은 메시지는 버려도 된다
    }
}
