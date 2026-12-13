package com.example.yanpaMarket_backend.auction.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;

import com.example.yanpaMarket_backend.auction.domain.Auction;
import com.example.yanpaMarket_backend.auction.domain.AuctionCategory;
import com.example.yanpaMarket_backend.auction.domain.AuctionItemCondition;
import com.example.yanpaMarket_backend.auction.dto.BidHistoryResponse;
import com.example.yanpaMarket_backend.auction.dto.BidRequest;
import com.example.yanpaMarket_backend.auction.dto.BidResponse;
import com.example.yanpaMarket_backend.auction.dto.BidUpdateMessage;
import com.example.yanpaMarket_backend.auction.repository.AuctionRepository;
import com.example.yanpaMarket_backend.auction.repository.BidRepository;
import com.example.yanpaMarket_backend.auction.service.AuctionCloseService.CloseResult;
import com.example.yanpaMarket_backend.common.util.PublicIdGenerator;
import com.example.yanpaMarket_backend.user.domain.User;
import com.example.yanpaMarket_backend.user.domain.UserStatus;
import com.example.yanpaMarket_backend.user.repository.UserRepository;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.domain.PageRequest;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/**
 * [무엇] 실시간 메시지·REST 응답에 담기는 version(= Auction.version, 커밋된 값)과 입찰 ID를 검증한다.
 * [왜] 프론트가 version으로 오래된 데이터를 버리므로, 메시지의 version이 "커밋된 DB 값"과 정확히 같아야 한다.
 * @Transactional 미사용: 각 입찰/종료가 실제 커밋되어야 DB 값과 비교할 수 있다.
 */
@SpringBootTest
@ActiveProfiles("test")
class AuctionVersionTest {

    private static final long START = 10000L;
    private static final long INC = 10000L;

    @Autowired BidService bidService;
    @Autowired AuctionCloseService closeService;
    @Autowired UserRepository userRepository;
    @Autowired AuctionRepository auctionRepository;
    @Autowired BidRepository bidRepository;
    @Autowired AuctionService auctionService;

    @MockitoSpyBean SimpMessagingTemplate messagingTemplate;

    private final List<Object> sentPayloads = Collections.synchronizedList(new ArrayList<>());

    private Long auctionId;
    private String auctionPublicId;
    private String bidder1;
    private String bidder2;
    private final List<Long> createdUserIds = new ArrayList<>();

    @BeforeEach
    void setUp() {
        sentPayloads.clear();
        // 실제 전송 대신 payload를 호출 순서대로 기록한다.
        doAnswer(invocation -> {
            sentPayloads.add(invocation.getArgument(1));
            return null;
        }).when(messagingTemplate).convertAndSend(anyString(), any(Object.class));

        createdUserIds.clear();
        User seller = saveUser(user("s-ver@y.com", "010-8000-0000"));
        bidder1 = saveUser(user("b1-ver@y.com", "010-8000-0001")).getPublicId();
        bidder2 = saveUser(user("b2-ver@y.com", "010-8000-0002")).getPublicId();

        LocalDateTime now = LocalDateTime.now();
        Auction auction = auctionRepository.save(Auction.builder()
                .publicId(PublicIdGenerator.newUlid())
                .sellerUserId(seller.getId())
                .title("버전 검증 경매").description("설명")
                .category(AuctionCategory.ETC).itemCondition(AuctionItemCondition.USED)
                .startPrice(START).buyNowPrice(null)
                .startAt(now.minusMinutes(1)).endAt(now.plusHours(1)).build());
        auctionId = auction.getId();
        auctionPublicId = auction.getPublicId();
    }

    @AfterEach
    void tearDown() {
        // 이 테스트가 만든 행만 FK 순서(입찰 → 경매 → 사용자)대로 지운다.
        bidRepository.deleteAll(bidRepository.findAll().stream()
                .filter(b -> b.getAuctionId().equals(auctionId)).toList());
        auctionRepository.deleteById(auctionId);
        userRepository.deleteAllById(createdUserIds);
    }

    @Test
    void 입찰_1건마다_version이_정확히_1_오르고_메시지와_응답의_version은_커밋된_DB값이다() {
        int v0 = auctionRepository.findById(auctionId).orElseThrow().getVersion();
        BidResponse r1 = bidService.placeBid(bidder1, auctionPublicId, new BidRequest(START + INC));
        BidResponse r2 = bidService.placeBid(bidder2, auctionPublicId, new BidRequest(START + 2 * INC));
        int dbVersion = auctionRepository.findById(auctionId).orElseThrow().getVersion();

        assertThat(r1.version()).isEqualTo(v0 + 1);
        assertThat(r2.version()).isEqualTo(v0 + 2);
        assertThat(dbVersion).isEqualTo(r2.version());

        List<BidUpdateMessage> sent = sentPayloads.stream()
                .filter(BidUpdateMessage.class::isInstance).map(BidUpdateMessage.class::cast).toList();
        assertThat(sent).extracting(BidUpdateMessage::version).containsExactly(v0 + 1, v0 + 2);
        assertThat(sent.get(1).bidId()).isEqualTo(r2.bidId());
        assertThat(sent.get(1).bidCreatedAt()).isEqualTo(r2.createdAt());
    }

    @Test
    void 종료하면_version이_1_오르고_종료_메시지의_version은_커밋된_DB값이다() {
        bidService.placeBid(bidder1, auctionPublicId, new BidRequest(START + INC));
        int vBeforeClose = auctionRepository.findById(auctionId).orElseThrow().getVersion();

        // endAt(1시간 뒤)을 지난 시각으로 종료를 돌린다.
        List<CloseResult> results = closeService.closeExpiredWithDestination(LocalDateTime.now().plusHours(2));

        // 다른 테스트가 남긴 만료 경매가 섞일 수 있으니 이 테스트의 경매 결과만 고른다.
        List<CloseResult> mine = results.stream()
                .filter(r -> r.auctionPublicId().equals(auctionPublicId)).toList();
        assertThat(mine).hasSize(1);
        int dbVersion = auctionRepository.findById(auctionId).orElseThrow().getVersion();
        assertThat(mine.get(0).message().version()).isEqualTo(dbVersion).isEqualTo(vBeforeClose + 1);
    }

    @Test
    void 입찰_내역_항목의_bidId는_입찰_응답의_bidId와_같다() {
        BidResponse r = bidService.placeBid(bidder1, auctionPublicId, new BidRequest(START + INC));
        BidHistoryResponse h = bidService.getBids(auctionPublicId, PageRequest.of(0, 50));
        assertThat(h.content().get(0).bidId()).isEqualTo(r.bidId());
    }

    @Test
    void 경매_상세_응답의_version은_커밋된_DB값이다() {
        bidService.placeBid(bidder1, auctionPublicId, new BidRequest(START + INC));
        int dbVersion = auctionRepository.findById(auctionId).orElseThrow().getVersion();

        assertThat(auctionService.getDetail(auctionPublicId).version()).isEqualTo(dbVersion);
    }

    private User saveUser(User u) {
        User saved = userRepository.save(u);
        createdUserIds.add(saved.getId());
        return saved;
    }

    private User user(String email, String phone) {
        return User.builder().publicId(PublicIdGenerator.newUlid())
                .email(email).nickname("유저").phone(phone)
                .isAdmin(false).status(UserStatus.ACTIVE).marketingOptIn(false).build();
    }
}
