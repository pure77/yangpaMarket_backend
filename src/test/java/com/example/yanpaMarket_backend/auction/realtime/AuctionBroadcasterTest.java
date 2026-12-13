package com.example.yanpaMarket_backend.auction.realtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.example.yanpaMarket_backend.auction.dto.BidUpdateMessage;
import com.example.yanpaMarket_backend.config.RedissonConfig;
import com.example.yanpaMarket_backend.support.RedisTestSupport;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.redisson.Redisson;
import org.redisson.api.RTopic;
import org.redisson.api.RedissonClient;
import org.redisson.client.RedisException;
import org.springframework.messaging.simp.SimpMessageSendingOperations;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * [무엇] AuctionBroadcaster: 로컬 전송 + 대기열 + Redis RTopic 중계 검증.
 * [서버 2대 재현] RedissonClient 2개로 서버 A·B를 만들고, 로컬 전송은 SimpMessageSendingOperations 목에 기록한다.
 * [구독 대기] 고정 sleep 대신 A가 "준비 메시지"를 보내 B 목에 도착할 때까지 반복해 구독 완료를 확인한다(준비 메시지는 기록에서 뺀다).
 */
class AuctionBroadcasterTest extends RedisTestSupport {

    private static final Duration WAIT = Duration.ofSeconds(5);
    private static final String DEST = "/topic/auction/x";
    private static final String PROBE_DEST = "/topic/probe";

    private final ObjectMapper mapper = JsonMapper.builder().findAndAddModules().build();
    private RedissonClient clientA;
    private RedissonClient clientB;
    private SimpMessageSendingOperations msgA;
    private SimpMessageSendingOperations msgB;
    private AuctionBroadcaster serverA;
    private AuctionBroadcaster serverB;

    @BeforeEach
    void setUp() {
        clientA = newClient();
        clientB = newClient();
        msgA = mock(SimpMessageSendingOperations.class);
        msgB = mock(SimpMessageSendingOperations.class);
        serverA = new AuctionBroadcaster(msgA, AuctionBroadcaster.topicOf(clientA), mapper, 1000, "A");
        serverB = new AuctionBroadcaster(msgB, AuctionBroadcaster.topicOf(clientB), mapper, 1000, "B");
    }

    @AfterEach
    void tearDown() {
        serverA.shutdown();
        serverB.shutdown();
        clientA.shutdown();
        clientB.shutdown();
    }

    @Test
    void A에서_보내면_A는_로컬로_1번_B는_중계로_1번_받는다() {
        subscribeBoth();
        long relayedBefore = serverB.stats().relayed();      // 준비 메시지로 이미 올라간 값은 뺀다

        serverA.broadcast(DEST, message(7));

        assertThat(waitUntil(() -> sent(msgB, DEST).size() == 1)).as("B가 중계로 받는다").isTrue();
        assertThat(sent(msgA, DEST)).as("A는 로컬로 정확히 1번").hasSize(1);
        assertThat(serverA.stats().relayed()).as("자기 메시지는 무시").isZero();
        assertThat(serverB.stats().relayed() - relayedBefore).isEqualTo(1);
        assertThat(serverA.stats().published()).isPositive();
    }

    @Test
    void 중계된_payload의_JSON은_로컬_payload의_JSON과_같다() throws Exception {
        subscribeBoth();
        BidUpdateMessage original = message(7);

        serverA.broadcast(DEST, original);

        assertThat(waitUntil(() -> sent(msgB, DEST).size() == 1)).isTrue();
        Object relayedPayload = sent(msgB, DEST).get(0);
        assertThat(relayedPayload).isInstanceOf(JsonNode.class);
        assertThat(mapper.writeValueAsString(relayedPayload)).isEqualTo(mapper.writeValueAsString(original));
    }

    @Test
    void 한_서버에서_연속으로_보낸_메시지는_다른_서버에_보낸_순서대로_도착한다() {
        subscribeBoth();

        for (int v = 1; v <= 200; v++) {
            serverA.broadcast(DEST, message(v));
        }

        assertThat(waitUntil(() -> sent(msgB, DEST).size() == 200)).as("200개 모두 도착").isTrue();
        List<Integer> versions = new ArrayList<>();
        for (Object p : sent(msgB, DEST)) {
            versions.add(((JsonNode) p).get("version").asInt());
        }
        List<Integer> expected = new ArrayList<>();
        for (int v = 1; v <= 200; v++) {
            expected.add(v);
        }
        assertThat(versions).isEqualTo(expected);
    }

    @Test
    void 발행_스레드가_멈춰도_broadcast는_즉시_끝난다() {
        CountDownLatch release = new CountDownLatch(1);
        RTopic stuck = mock(RTopic.class);
        Mockito.when(stuck.publish(Mockito.any())).thenAnswer(inv -> {
            release.await();
            return 0L;
        });
        SimpMessageSendingOperations msg = mock(SimpMessageSendingOperations.class);
        AuctionBroadcaster b = new AuctionBroadcaster(msg, stuck, mapper, 2, "S");
        try {
            long start = System.nanoTime();
            for (int i = 0; i < 10; i++) {
                b.broadcast(DEST, message(i));
            }
            long elapsedMs = (System.nanoTime() - start) / 1_000_000;

            assertThat(elapsedMs).as("발행이 막혀도 호출자는 안 기다린다").isLessThan(200);
            assertThat(sent(msg, DEST)).hasSize(10);
            assertThat(b.stats().dropped()).as("1 실행 중 + 2 대기 + 나머지 버림").isGreaterThanOrEqualTo(7);
        } finally {
            release.countDown();
            b.shutdown();
        }
    }

    @Test
    void 발행이_실패해도_로컬_전송은_된다() {
        RTopic failing = mock(RTopic.class);
        Mockito.when(failing.publish(Mockito.any())).thenThrow(new RedisException("down"));
        SimpMessageSendingOperations msg = mock(SimpMessageSendingOperations.class);
        AuctionBroadcaster b = new AuctionBroadcaster(msg, failing, mapper, 10, "F");
        try {
            b.broadcast(DEST, message(1));

            assertThat(sent(msg, DEST)).hasSize(1);
            assertThat(waitUntil(() -> b.stats().publishFailures() == 1)).isTrue();
            assertThat(b.stats().published()).isZero();
        } finally {
            b.shutdown();
        }
    }

    @Test
    void Redis가_없는_서버1대_모드에서는_로컬로만_보낸다() {
        SimpMessageSendingOperations msg = mock(SimpMessageSendingOperations.class);
        AuctionBroadcaster single = new AuctionBroadcaster(msg, null, mapper, 10, "single");
        try {
            single.broadcast(DEST, message(1));
            single.ensureSubscribed();       // topic 없음 → 아무것도 안 한다(예외 없음)

            assertThat(sent(msg, DEST)).hasSize(1);
            assertThat(single.stats()).isEqualTo(new BroadcastStats(0, 0, 0, 0));
        } finally {
            single.shutdown();
        }
    }

    // ── 도우미 ─────────────────────────────────────────────

    /** 양쪽 구독을 걸고, A의 준비 메시지가 B에 도착할 때까지 반복해 구독 완료를 확인한다. */
    private void subscribeBoth() {
        serverA.ensureSubscribed();
        serverB.ensureSubscribed();
        assertThat(waitUntil(() -> {
            serverA.broadcast(PROBE_DEST, "probe");
            sleep(50);
            return !sent(msgB, PROBE_DEST).isEmpty();
        })).as("B 구독 완료 대기").isTrue();
        // B가 늦게 구독된 A에게도 도착했는지(A→B만 필요) — 준비 메시지가 더 올 수 있으므로 잠시 비운 뒤 기준선을 만든다
        sleep(200);
        Mockito.clearInvocations(msgA, msgB);
    }

    /** 목에 기록된 convertAndSend(destination, payload) 중 destination이 같은 payload 목록. */
    private static List<Object> sent(SimpMessageSendingOperations msg, String destination) {
        List<Object> out = new ArrayList<>();
        for (var inv : Mockito.mockingDetails(msg).getInvocations()) {
            if (inv.getMethod().getName().equals("convertAndSend") && inv.getArguments().length == 2
                    && destination.equals(inv.getArguments()[0])) {
                out.add(inv.getArguments()[1]);
            }
        }
        return out;
    }

    private static BidUpdateMessage message(int version) {
        return BidUpdateMessage.of(10_000L + version, version, 120, "홍*동", version, "bid-" + version,
                LocalDateTime.of(2026, 12, 13, 10, 0, 0, 123_000_000));
    }

    private static RedissonClient newClient() {
        return Redisson.create(RedissonConfig.config(redisHost(), redisPort(), "", 0,
                Duration.ofSeconds(2), Duration.ofSeconds(2)));
    }

    private static boolean waitUntil(BooleanSupplier condition) {
        long deadline = System.nanoTime() + WAIT.toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return true;
            }
            sleep(20);
        }
        return condition.getAsBoolean();
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
