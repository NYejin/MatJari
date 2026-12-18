package com.matjari.service;

import com.matjari.domain.Performance;
import com.matjari.domain.PerformanceSession;
import com.matjari.domain.User;
import com.matjari.dto.request.PerformanceCreateRequest;
import com.matjari.dto.response.PageResponse;
import com.matjari.dto.response.PerformanceDetailResponse;
import com.matjari.dto.response.PerformanceSummaryResponse;
import com.matjari.exception.ConflictException;
import com.matjari.exception.FieldValidationException;
import com.matjari.exception.NotFoundException;
import com.matjari.exception.MatJariException;
import com.matjari.repository.PerformanceRepository;
import com.matjari.repository.PerformanceSessionRepository;
import com.matjari.repository.PerformanceZoneRepository;
import com.matjari.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import static com.matjari.service.PerformanceFixtures.NOW;
import static com.matjari.service.PerformanceFixtures.performance;
import static com.matjari.service.PerformanceFixtures.session;
import static com.matjari.service.PerformanceFixtures.uniqueViolation;
import static com.matjari.service.PerformanceFixtures.user;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PerformanceServiceTest {

    private static final String URL = "https://tickets.interpark.com/goods/24013928?utm_source=kakao";
    private static final String KEY = "interpark:24013928";

    private PerformanceRepository performanceRepository;
    private PerformanceSessionRepository sessionRepository;
    private PerformanceZoneRepository zoneRepository;
    private UserRepository userRepository;
    private PerformanceService service;
    private TicketService ticketService;

    private final User registrant = user(1L, "등록자");
    private final String kspo = "KSPO DOME";

    @BeforeEach
    void setUp() {
        performanceRepository = mock(PerformanceRepository.class);
        sessionRepository = mock(PerformanceSessionRepository.class);
        zoneRepository = mock(PerformanceZoneRepository.class);
        userRepository = mock(UserRepository.class);
        ticketService = mock(TicketService.class);
        service = new PerformanceService(performanceRepository, sessionRepository, zoneRepository, userRepository,
                new SourceKeyResolver(), PerformanceFixtures.timePolicy(),
                PerformanceFixtures.noopTransactionManager(), ticketService);

        when(userRepository.findById(1L)).thenReturn(Optional.of(registrant));
    }

    private void stubInserts() {
        when(performanceRepository.saveAndFlush(any(Performance.class))).thenAnswer(inv -> {
            Performance p = inv.getArgument(0);
            ReflectionTestUtils.setField(p, "id", 100L);
            return p;
        });
        AtomicLong ids = new AtomicLong(1000);
        when(sessionRepository.save(any(PerformanceSession.class))).thenAnswer(inv -> {
            PerformanceSession s = inv.getArgument(0);
            ReflectionTestUtils.setField(s, "id", ids.incrementAndGet());
            return s;
        });
    }

    private static PerformanceCreateRequest request(List<LocalDateTime> sessions) {
        return new PerformanceCreateRequest(URL, "  두아 리파   내한 ", " KSPO   DOME ", sessions);
    }

    // ---- create ----

    @Test
    void createStoresNormalizedKeyAndSortedDedupedSessions() {
        stubInserts();
        LocalDateTime d1 = NOW.plusDays(10).withHour(19).withMinute(0);
        PerformanceDetailResponse detail = service.create(1L, request(List.of(
                d1.plusDays(1), d1.withSecond(30), d1, d1.plusDays(1).withSecond(59))));

        assertThat(detail.id()).isEqualTo(100L);
        assertThat(detail.title()).isEqualTo("두아 리파 내한");
        assertThat(detail.sourceUrl()).isEqualTo(URL);
        assertThat(detail.venueName()).isEqualTo("KSPO DOME");
        assertThat(detail.registrant().nickname()).isEqualTo("등록자");
        assertThat(detail.canEdit()).isTrue();
        assertThat(detail.sessions()).extracting("startsAt").containsExactly(d1, d1.plusDays(1));
        // 검증 전 사전 확인 + insert 트랜잭션 안 재확인
        verify(performanceRepository, org.mockito.Mockito.times(2)).findIdBySourceKey(KEY);
    }

    @Test
    void createWithTicketLocksUserFirstAndInsertsTicketOnChosenSession() {
        stubInserts();
        LocalDateTime d1 = NOW.plusDays(10).withHour(19).withMinute(0);
        TicketService.SeatInput seat = new TicketService.SeatInput("A구역", "A구역", "3", "3", "12", "12");
        when(ticketService.normalizeSeat("A구역", "3열", "12번")).thenReturn(seat);
        when(ticketService.lockActiveUser(1L)).thenReturn(registrant);

        service.create(1L, new PerformanceCreateRequest(URL, "제목", kspo, List.of(d1, d1.plusDays(1)), null, null,
                new PerformanceCreateRequest.TicketInput(d1.plusDays(1).withSecond(20), "A구역", "3열", "12번")));

        var order = inOrder(ticketService, performanceRepository);
        order.verify(ticketService).lockActiveUser(1L);   // 티켓 등록과 같이 users 잠금이 먼저
        order.verify(performanceRepository).saveAndFlush(any(Performance.class));
        order.verify(ticketService).insertLocked(org.mockito.ArgumentMatchers.eq(registrant),
                org.mockito.ArgumentMatchers.argThat(s -> s.getStartsAt().equals(d1.plusDays(1))),
                org.mockito.ArgumentMatchers.eq(seat));
        verify(userRepository, never()).findById(any());
    }

    @Test
    void createWithTicketOnUnknownSessionOrBadSeatIs400BeforeInsert() {
        LocalDateTime d1 = NOW.plusDays(10).withHour(19).withMinute(0);
        when(ticketService.normalizeSeat(any(), any(), any())).thenReturn(
                new TicketService.SeatInput("A", "A", "1", "1", "1", "1"));
        assertThatThrownBy(() -> service.create(1L, new PerformanceCreateRequest(URL, "제목", kspo, List.of(d1), null, null,
                new PerformanceCreateRequest.TicketInput(d1.plusHours(1), "A", "1", "1"))))
                .isInstanceOfSatisfying(FieldValidationException.class,
                        e -> assertThat(e.getField()).isEqualTo("ticket.sessionStartsAt"));

        when(ticketService.normalizeSeat(any(), any(), any())).thenThrow(FieldValidationException.ofAll(
                new java.util.LinkedHashMap<>(java.util.Map.of("row", "열을 확인해주세요."))));
        assertThatThrownBy(() -> service.create(1L, new PerformanceCreateRequest(URL, "제목", kspo, List.of(d1), null, null,
                new PerformanceCreateRequest.TicketInput(d1, "A", "-3", "1"))))
                .isInstanceOfSatisfying(FieldValidationException.class,
                        e -> assertThat(e.getErrors()).containsOnlyKeys("ticket.row"));
        verify(performanceRepository, never()).saveAndFlush(any());
        verify(ticketService, never()).insertLocked(any(), any(), any());
    }

    @Test
    void createDuplicateLinkIs409WithExistingId() {
        when(performanceRepository.findIdBySourceKey(KEY)).thenReturn(Optional.of(77L));

        assertThatThrownBy(() -> service.create(1L, request(List.of(NOW.plusDays(3)))))
                .isInstanceOfSatisfying(ConflictException.class, e -> {
                    assertThat(e.getMessage()).isEqualTo("이미 등록된 공연입니다.");
                    assertThat(e.getDetails()).containsEntry("performanceId", 77L);
                });
        verify(performanceRepository, never()).saveAndFlush(any());
    }

    @Test
    void createRaceOnSourceKeyIs409WithWinnerId() {
        when(performanceRepository.findIdBySourceKey(KEY))
                .thenReturn(Optional.empty())    // 검증 전 사전 확인
                .thenReturn(Optional.empty())    // insert 트랜잭션 안 확인
                .thenReturn(Optional.of(88L));   // 레이스(unique 위반) 후 새 트랜잭션 재조회
        when(performanceRepository.saveAndFlush(any(Performance.class)))
                .thenThrow(uniqueViolation("performance", "uk_performance_source_key"));

        assertThatThrownBy(() -> service.create(1L, request(List.of(NOW.plusDays(3)))))
                .isInstanceOfSatisfying(ConflictException.class,
                        e -> assertThat(e.getDetails()).containsEntry("performanceId", 88L));
    }

    @Test
    void createRethrowsUnrelatedIntegrityViolation() {
        DataIntegrityViolationException other = uniqueViolation("performance_session", "something_else");
        stubInserts();
        when(sessionRepository.save(any(PerformanceSession.class))).thenThrow(other);

        assertThatThrownBy(() -> service.create(1L, request(List.of(NOW.plusDays(3))))).isSameAs(other);
    }

    @Test
    void createRejectsPastSessionsInvalidLinkTitleAndVenueName() {
        assertThatThrownBy(() -> service.create(1L, request(List.of(NOW.plusDays(1), NOW.minusMinutes(10)))))
                .isInstanceOfSatisfying(FieldValidationException.class, e -> {
                    assertThat(e.getField()).isEqualTo("sessions");
                    assertThat(e.getMessage()).isEqualTo("지난 일시는 등록할 수 없습니다.");
                });
        // 과거이면서 10분 단위가 아니면 단위 오류가 먼저
        assertThatThrownBy(() -> service.create(1L, request(List.of(NOW.minusMinutes(1)))))
                .isInstanceOfSatisfying(FieldValidationException.class, e -> {
                    assertThat(e.getField()).isEqualTo("sessions");
                    assertThat(e.getMessage()).isEqualTo("회차 시각은 10분 단위로 입력해주세요.");
                });
        assertThatThrownBy(() -> service.create(1L,
                new PerformanceCreateRequest("ftp://x.com/a", "제목", "KSPO DOME", List.of(NOW.plusDays(1)))))
                .isInstanceOfSatisfying(FieldValidationException.class,
                        e -> assertThat(e.getField()).isEqualTo("sourceUrl"));
        assertThatThrownBy(() -> service.create(1L,
                new PerformanceCreateRequest(URL, "가".repeat(201), "KSPO DOME", List.of(NOW.plusDays(1)))))
                .isInstanceOfSatisfying(FieldValidationException.class,
                        e -> assertThat(e.getField()).isEqualTo("title"));
        assertThatThrownBy(() -> service.create(1L,
                new PerformanceCreateRequest(URL, "제목", "  ", List.of(NOW.plusDays(1)))))
                .isInstanceOfSatisfying(FieldValidationException.class, e -> {
                    assertThat(e.getField()).isEqualTo("venueName");
                    assertThat(e.getMessage()).isEqualTo("공연장 이름을 입력해주세요.");
                });
        assertThatThrownBy(() -> service.create(1L,
                new PerformanceCreateRequest(URL, "제목", "가".repeat(101), List.of(NOW.plusDays(1)))))
                .isInstanceOfSatisfying(FieldValidationException.class, e -> {
                    assertThat(e.getField()).isEqualTo("venueName");
                    assertThat(e.getMessage()).isEqualTo("공연장 이름은 100자 이하로 입력해주세요.");
                });
    }

    @Test
    void createAllowsSessionStartingThisMinute() {
        stubInserts();
        PerformanceDetailResponse detail = service.create(1L, request(List.of(NOW.withSecond(5))));
        assertThat(detail.sessions()).extracting("startsAt").containsExactly(NOW);
    }

    @Test
    void createByDeletedUserIsAuthenticationFailure() {
        when(userRepository.findById(1L)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.create(1L, request(List.of(NOW.plusDays(1)))))
                .isInstanceOf(AuthenticationException.class);
    }

    // ---- lookup / get / search ----

    @Test
    void lookupUsesSourceKey() {
        when(performanceRepository.findIdBySourceKey(KEY)).thenReturn(Optional.of(5L));
        assertThat(service.lookup("http://ticket.interpark.com/Ticket/Goods/GoodsInfo.asp?GoodsCode=24013928"))
                .satisfies(r -> {
                    assertThat(r.exists()).isTrue();
                    assertThat(r.performanceId()).isEqualTo(5L);
                });
        assertThat(service.lookup("https://example.com/x").exists()).isFalse();
    }

    @Test
    void getMarksCanEditOnlyForRegistrant() {
        Performance p = performance(100L, kspo, registrant);
        when(performanceRepository.findDetailById(100L)).thenReturn(Optional.of(p));
        when(sessionRepository.findByPerformance_IdOrderByStartsAtAsc(100L))
                .thenReturn(List.of(session(1L, p, NOW.plusDays(1))));

        assertThat(service.get(100L, 1L).canEdit()).isTrue();
        assertThat(service.get(100L, 2L).canEdit()).isFalse();
        assertThatThrownBy(() -> service.get(404L, 1L)).isInstanceOf(NotFoundException.class);
    }

    @Test
    void searchMapsStatsAndClampsPaging() {
        Performance p1 = performance(100L, kspo, registrant);
        Performance p2 = performance(101L, kspo, registrant);
        when(performanceRepository.search(eq("%두아!_리파%"), eq(NOW), eq(NOW.toLocalDate().atStartOfDay()), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(p1, p2), PageRequest.of(0, 50), 2));
        PerformanceSessionRepository.SessionStats stats = new PerformanceSessionRepository.SessionStats() {
            public Long getPerformanceId() { return 100L; }
            public Long getSessionCount() { return 3L; }
            public LocalDateTime getNextStartsAt() { return NOW.plusDays(2); }
        };
        when(sessionRepository.findStats(List.of(100L, 101L), NOW)).thenReturn(List.of(stats));

        PageResponse<PerformanceSummaryResponse> page = service.search(" 두아_리파 ", 0, 500, null);

        assertThat(page.size()).isEqualTo(50);
        assertThat(page.totalElements()).isEqualTo(2);
        assertThat(page.content().get(0).nextSessionStartsAt()).isEqualTo(NOW.plusDays(2));
        assertThat(page.content().get(0).sessionCount()).isEqualTo(3);
        assertThat(page.content().get(0).venueName()).isEqualTo("KSPO DOME");
        assertThat(page.content().get(1).nextSessionStartsAt()).isNull();
        assertThat(page.content().get(1).sessionCount()).isZero();
        assertThatThrownBy(() -> service.search(null, -1, 20, null)).isInstanceOf(FieldValidationException.class);
    }

    // ---- 리뷰 반영 ----

    @Test
    void duplicateLinkIs409EvenWhenTitleAndSessionsAreInvalid() {
        when(performanceRepository.findIdBySourceKey(KEY)).thenReturn(Optional.of(77L));

        assertThatThrownBy(() -> service.create(1L,
                new PerformanceCreateRequest(URL, "가".repeat(300), "KSPO DOME", List.of(NOW.minusDays(3)))))
                .isInstanceOfSatisfying(ConflictException.class,
                        e -> assertThat(e.getDetails()).containsEntry("performanceId", 77L));
    }

    @Test
    void searchUsesAsOfTruncatedToMinuteInsteadOfNow() {
        LocalDateTime asOf = LocalDateTime.of(2026, 10, 1, 9, 30, 45);
        LocalDateTime truncated = LocalDateTime.of(2026, 10, 1, 9, 30);
        when(performanceRepository.search(eq("%"), eq(truncated), eq(truncated.toLocalDate().atStartOfDay()), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(performance(100L, kspo, registrant)), PageRequest.of(0, 20), 1));

        service.search(null, 0, 20, asOf);

        verify(sessionRepository).findStats(List.of(100L), truncated);
    }

    @Test
    void searchIncludeEndedWidensTheSessionFloorButKeepsNowForOrdering() {
        LocalDateTime asOf = LocalDateTime.of(2026, 10, 1, 9, 30);
        when(performanceRepository.search(eq("%"), eq(asOf), eq(LocalDateTime.of(2000, 1, 1, 0, 0)), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(performance(100L, kspo, registrant)), PageRequest.of(0, 20), 1));

        assertThat(service.search(null, 0, 20, asOf, true).content()).hasSize(1);

        verify(sessionRepository).findStats(List.of(100L), asOf);
    }

    // ---- 10분 단위 ----

    @Test
    void createAcceptsMinutesZeroTenAndFiftyAndTruncatesSeconds() {
        stubInserts();
        LocalDateTime base = NOW.plusDays(2).withHour(19).withMinute(0);
        PerformanceDetailResponse detail = service.create(1L, request(List.of(
                base.withMinute(50), base, base.withMinute(10).withSecond(59))));

        assertThat(detail.sessions()).extracting("startsAt")
                .containsExactly(base, base.withMinute(10), base.withMinute(50));
    }

    @Test
    void createRejectsWholeRequestWhenAnySessionIsNotTenMinuteStep() {
        LocalDateTime ok = NOW.plusDays(2).withHour(19).withMinute(0);
        for (int minute : new int[]{1, 44, 59}) {
            assertThatThrownBy(() -> service.create(1L, request(List.of(ok, ok.withMinute(minute)))))
                    .isInstanceOfSatisfying(FieldValidationException.class, e -> {
                        assertThat(e.getField()).isEqualTo("sessions");
                        assertThat(e.getMessage()).isEqualTo("회차 시각은 10분 단위로 입력해주세요.");
                    });
        }
        verify(performanceRepository, never()).saveAndFlush(any());
    }

    // ---- 구역 (V21) ----

    private static PerformanceCreateRequest.ZoneInput zone(String name, Object shape) {
        return new PerformanceCreateRequest.ZoneInput(name, shape);
    }

    private static List<List<List<Integer>>> tri(int offset) {
        return List.of(List.of(List.of(offset, 0), List.of(offset + 10, 0), List.of(offset, 10)));
    }

    private static PerformanceCreateRequest zoneRequest(List<PerformanceCreateRequest.ZoneInput> zones,
                                                        java.math.BigDecimal aspect) {
        return new PerformanceCreateRequest(URL, "제목", "KSPO DOME", List.of(NOW.plusDays(2)), zones, aspect);
    }

    @Test
    void createSavesZonesInInputOrderAfterPerformanceAndReturnsThem() {
        stubInserts();
        PerformanceDetailResponse detail = service.create(1L, zoneRequest(List.of(
                zone(" A  구역 ", List.of(List.of(List.of(0.4, 999.6), List.of(10, 0), List.of(10, 10)))),
                zone("스탠딩", null),
                zone("a구역", tri(100))), new java.math.BigDecimal("1.23456")));

        @SuppressWarnings("unchecked")
        org.mockito.ArgumentCaptor<List<com.matjari.domain.PerformanceZone>> captor =
                org.mockito.ArgumentCaptor.forClass(List.class);
        InOrder order = inOrder(performanceRepository, zoneRepository);
        order.verify(performanceRepository).saveAndFlush(any(Performance.class));
        order.verify(zoneRepository).saveAll(captor.capture());
        assertThat(captor.getValue()).extracting("name", "nameKey", "sortOrder")
                .containsExactly(org.assertj.core.groups.Tuple.tuple("A 구역", "A구역", (short) 0),
                        org.assertj.core.groups.Tuple.tuple("스탠딩", "스탠딩", (short) 1));
        assertThat(detail.zones()).extracting("name").containsExactly("A 구역", "스탠딩");
        assertThat(detail.zones().get(0).shapePolygons()).hasSize(2); // 같은 키 두 구역의 조각이 이어 붙음
        assertThat(detail.zones().get(0).shapePolygons().get(0).get(0)).containsExactly(0, 1000);
        assertThat(detail.seatmapAspect()).isEqualByComparingTo("1.235");
    }

    @Test
    void createWithoutZonesWritesNoZoneRows() {
        stubInserts();
        PerformanceDetailResponse detail = service.create(1L, request(List.of(NOW.plusDays(2))));

        verify(zoneRepository, never()).saveAll(any());
        assertThat(detail.zones()).isEmpty();
        assertThat(detail.seatmapAspect()).isNull();
    }

    @Test
    void createRejectsTooLongZoneNameBeforeAnyInsert() {
        assertThatThrownBy(() -> service.create(1L, zoneRequest(List.of(zone("가".repeat(31), null)), null)))
                .isInstanceOfSatisfying(FieldValidationException.class,
                        e -> assertThat(e.getField()).isEqualTo("zones"));
        verify(performanceRepository, never()).saveAndFlush(any());
    }

    @Test
    void getReturnsZonesAndSearchCountsZonesInOneQuery() {
        Performance p = performance(100L, "KSPO DOME", registrant);
        when(performanceRepository.findDetailById(100L)).thenReturn(Optional.of(p));
        when(sessionRepository.findByPerformance_IdOrderByStartsAtAsc(100L)).thenReturn(List.of());
        when(zoneRepository.findByPerformanceIdOrderBySortOrderAscIdAsc(100L)).thenReturn(List.of(
                com.matjari.domain.PerformanceZone.create(p, "A", "A", 0, tri(0))));
        assertThat(service.get(100L, 1L).zones()).extracting("name").containsExactly("A");

        when(performanceRepository.search(any(), any(), any(), any(Pageable.class))).thenReturn(new PageImpl<>(
                List.of(p, performance(101L, "V", registrant)), PageRequest.of(0, 20), 2));
        PerformanceZoneRepository.ZoneCount count = mock(PerformanceZoneRepository.ZoneCount.class);
        when(count.getPerformanceId()).thenReturn(100L);
        when(count.getZoneCount()).thenReturn(3L);
        when(zoneRepository.countByPerformanceIds(any())).thenReturn(List.of(count));
        assertThat(service.search(null, 0, 20, null).content()).extracting("zoneCount").containsExactly(3L, 0L);
        verify(zoneRepository).countByPerformanceIds(List.of(100L, 101L));
    }

    @Test
    void getZonesIs404ForUnknownPerformance() {
        when(performanceRepository.findById(9L)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.getZones(9L)).isInstanceOf(NotFoundException.class);
    }

    // ---- 원본 좌석표 이미지 위치 (V31) ----

    private static final com.matjari.dto.response.SeatmapImageResponse IMAGE = new com.matjari.dto.response.SeatmapImageResponse(
            "https://cdnticket.melon.co.kr/resource/image/upload/product/a.jpg",
            new java.math.BigDecimal("0.100000"), new java.math.BigDecimal("0.200000"),
            new java.math.BigDecimal("0.800000"), new java.math.BigDecimal("0.500000"));

    @Test
    void createStoresSeatmapImageOnlyFromStoredResultWhenShapedZonesExist() {
        stubInserts();
        SeatmapImageService images = mock(SeatmapImageService.class);
        when(images.findStored(eq(KEY), any())).thenReturn(Optional.of(IMAGE));
        service.setSeatmapImages(images);
        service.create(1L, zoneRequest(List.of(zone("A", tri(0))), new java.math.BigDecimal("1.5")));

        org.mockito.ArgumentCaptor<Performance> saved = org.mockito.ArgumentCaptor.forClass(Performance.class);
        verify(performanceRepository).saveAndFlush(saved.capture());
        assertThat(saved.getValue().getSeatmapImageUrl()).isEqualTo(IMAGE.url());
        assertThat(saved.getValue().getSeatmapCropLeft()).isEqualByComparingTo("0.1");
        assertThat(saved.getValue().getSeatmapCropHeight()).isEqualByComparingTo("0.5");
        verify(images).findStored(eq(KEY), eq(new java.math.BigDecimal("1.500")));
    }

    @Test
    void createDoesNotLookUpSeatmapImageWithoutShapedZones() {
        stubInserts();
        SeatmapImageService images = mock(SeatmapImageService.class);
        when(images.findStored(any(), any())).thenReturn(Optional.of(IMAGE));
        service.setSeatmapImages(images);
        service.create(1L, zoneRequest(List.of(zone("스탠딩", null)), new java.math.BigDecimal("1.5")));

        org.mockito.ArgumentCaptor<Performance> saved = org.mockito.ArgumentCaptor.forClass(Performance.class);
        verify(performanceRepository).saveAndFlush(saved.capture());
        assertThat(saved.getValue().getSeatmapImageUrl()).isNull();
        verify(images, never()).findStored(any(), any());
    }

    @Test
    void createLeavesSeatmapImageNullWhenNoStoredResult() {
        stubInserts();
        SeatmapImageService images = mock(SeatmapImageService.class);
        when(images.findStored(any(), any())).thenReturn(Optional.empty());
        service.setSeatmapImages(images);
        service.create(1L, zoneRequest(List.of(zone("A", tri(0))), new java.math.BigDecimal("1.5")));

        org.mockito.ArgumentCaptor<Performance> saved = org.mockito.ArgumentCaptor.forClass(Performance.class);
        verify(performanceRepository).saveAndFlush(saved.capture());
        assertThat(saved.getValue().getSeatmapImageUrl()).isNull();
    }

    @Test
    void zonesResponseExposesSeatmapImageFromService() {
        Performance p = performance(100L, kspo, registrant);
        when(performanceRepository.findById(100L)).thenReturn(Optional.of(p));
        SeatmapImageService images = mock(SeatmapImageService.class);
        when(images.expose(p)).thenReturn(IMAGE);
        service.setSeatmapImages(images);

        assertThat(service.getZones(100L).seatmapImage()).isEqualTo(IMAGE);
    }

    @Test
    void zonesResponseListsPrimaryMapFirstThenAdditionalMapsAndSkipsEmptyPrimary() {
        Performance p = performance(100L, kspo, registrant);
        when(performanceRepository.findById(100L)).thenReturn(Optional.of(p));
        SourceMapService maps = mock(SourceMapService.class);
        var nol = new com.matjari.dto.response.PerformanceZonesResponse.MapItem(7L, "interpark", "인터파크(NOL)", false,
                "PENDING", null, null, List.of());
        when(maps.additionalMaps(p)).thenReturn(List.of(nol));
        service.setSourceMaps(maps);

        // 대표 지도에 구역이 없으면 대표 지도는 maps 에 넣지 않는다
        when(zoneRepository.findByPerformanceIdOrderBySortOrderAscIdAsc(100L)).thenReturn(List.of());
        assertThat(service.getZones(100L).maps()).containsExactly(nol);

        // 구역이 있으면 대표 지도가 먼저(sourceId null, primary true, READY)
        when(zoneRepository.findByPerformanceIdOrderBySortOrderAscIdAsc(100L)).thenReturn(List.of(
                com.matjari.domain.PerformanceZone.create(p, "A", "A", 0, null)));
        var response = service.getZones(100L);
        assertThat(response.zones()).hasSize(1);
        assertThat(response.maps()).hasSize(2);
        assertThat(response.maps().get(0).sourceId()).isNull();
        assertThat(response.maps().get(0).primary()).isTrue();
        assertThat(response.maps().get(0).status()).isEqualTo("READY");
        assertThat(response.maps().get(0).zones()).hasSize(1);
        assertThat(response.maps().get(1)).isEqualTo(nol);
    }

    // ---- 여러 예매처 링크 묶기(V32) ----

    private PerformanceSourceService sourceService() {
        PerformanceSourceService sources = mock(PerformanceSourceService.class);
        when(sources.findSimilar(any(), any(), any(), any())).thenReturn(List.of());
        when(sources.list(any(Performance.class))).thenReturn(List.of());
        service.setSources(sources);
        return sources;
    }

    private static com.matjari.dto.response.PerformanceSourceDtos.Candidate candidate(long id) {
        return new com.matjari.dto.response.PerformanceSourceDtos.Candidate(id, "공연 " + id, "KSPO DOME",
                NOW.plusDays(10), NOW.plusDays(12), 3, List.of("melon"));
    }

    @Test
    void lookupFindsLinkAddedToAnotherPerformance() {
        PerformanceSourceService sources = sourceService();
        when(performanceRepository.findIdBySourceKey(KEY)).thenReturn(Optional.empty());
        when(sources.findPerformanceIdBySourceKey(KEY)).thenReturn(Optional.of(55L));

        var found = service.lookup(URL);
        assertThat(found.exists()).isTrue();
        assertThat(found.performanceId()).isEqualTo(55L);

        when(sources.findPerformanceIdBySourceKey(KEY)).thenReturn(Optional.empty());
        assertThat(service.lookup(URL).exists()).isFalse();
    }

    @Test
    void createWithLinkAddedToAnotherPerformanceIs409() {
        PerformanceSourceService sources = sourceService();
        when(performanceRepository.findIdBySourceKey(KEY)).thenReturn(Optional.empty());
        when(sources.findPerformanceIdBySourceKey(KEY)).thenReturn(Optional.of(55L));

        assertThatThrownBy(() -> service.create(1L, request(List.of(NOW.plusDays(3)))))
                .isInstanceOfSatisfying(ConflictException.class,
                        e -> assertThat(e.getDetails()).containsEntry("performanceId", 55L));
        verify(performanceRepository, never()).saveAndFlush(any());
    }

    @Test
    void createWritesPrimarySourceRowAfterPerformanceInsert() {
        PerformanceSourceService sources = sourceService();
        stubInserts();

        service.create(1L, request(List.of(NOW.plusDays(3))));

        var order = inOrder(performanceRepository, sources);
        order.verify(performanceRepository).saveAndFlush(any(Performance.class));
        order.verify(sources).insertPrimary(any(Performance.class), eq(1L));
    }

    @Test
    void createWithSimilarPerformanceIs409WithCandidatesUnlessConfirmedOrAdmin() {
        PerformanceSourceService sources = sourceService();
        stubInserts();
        LocalDateTime d1 = NOW.plusDays(5).withHour(19).withMinute(0);
        when(sources.findSimilar(any(), any(), any(), any())).thenReturn(List.of(candidate(7L)));

        assertThatThrownBy(() -> service.create(1L, request(List.of(d1.plusDays(2), d1))))
                .isInstanceOfSatisfying(ConflictException.class, e -> {
                    assertThat(e.getDetails()).containsEntry("code", "SIMILAR_PERFORMANCE_EXISTS");
                    assertThat((List<?>) e.getDetails().get("candidates")).hasSize(1);
                });
        // 사용자가 확인한 제목·공연장·회차 날짜 범위(첫~마지막)로 찾는다
        verify(sources).findSimilar("두아 리파 내한", "KSPO DOME", d1.toLocalDate(), d1.plusDays(2).toLocalDate());
        verify(performanceRepository, never()).saveAndFlush(any());

        // confirmNewPerformance=true 면 통과
        PerformanceCreateRequest confirmed = new PerformanceCreateRequest(URL, "제목", kspo, List.of(d1), null, null, null, true);
        assertThat(service.create(1L, confirmed).id()).isEqualTo(100L);
        // false 는 통과하지 못한다
        PerformanceCreateRequest notConfirmed = new PerformanceCreateRequest(URL, "제목", kspo, List.of(d1), null, null, null, false);
        assertThatThrownBy(() -> service.create(1L, notConfirmed)).isInstanceOf(ConflictException.class);
    }

    @Test
    void adminSkipsSimilarPerformanceCheck() {
        PerformanceSourceService sources = sourceService();
        stubInserts();
        when(sources.findSimilar(any(), any(), any(), any())).thenReturn(List.of(candidate(7L)));

        assertThat(service.create(1L, request(List.of(NOW.plusDays(3))), true).id()).isEqualTo(100L);
        verify(sources, never()).findSimilar(any(), any(), any(), any());
    }

    @Test
    void createWithNoSimilarPerformanceNeedsNoConfirmation() {
        sourceService();
        stubInserts();
        assertThat(service.create(1L, request(List.of(NOW.plusDays(3)))).id()).isEqualTo(100L);
    }

    @Test
    void createRaceOnAddedLinkUniqueIs409WithWinnerId() {
        PerformanceSourceService sources = sourceService();
        stubInserts();
        when(performanceRepository.findIdBySourceKey(KEY)).thenReturn(Optional.empty());
        when(sources.findPerformanceIdBySourceKey(KEY))
                .thenReturn(Optional.empty())    // 사전 확인
                .thenReturn(Optional.empty())    // 트랜잭션 안 확인
                .thenReturn(Optional.of(99L));   // 레이스 뒤 재조회
        org.mockito.Mockito.doThrow(uniqueViolation("performance_source", "uk_performance_source_source_key"))
                .when(sources).insertPrimary(any(Performance.class), anyLong());

        assertThatThrownBy(() -> service.create(1L, request(List.of(NOW.plusDays(3)))))
                .isInstanceOfSatisfying(ConflictException.class,
                        e -> assertThat(e.getDetails()).containsEntry("performanceId", 99L));
    }

    @Test
    void detailExposesSourcesFromSourceServiceOrPrimaryOnly() {
        Performance p = performance(100L, kspo, registrant);
        when(performanceRepository.findDetailById(100L)).thenReturn(Optional.of(p));
        assertThat(service.get(100L, 1L).sources()).singleElement().satisfies(s -> {
            assertThat(s.primary()).isTrue();
            assertThat(s.site()).isEqualTo("interpark");
            assertThat(s.siteName()).isEqualTo("인터파크(NOL)");
        });

        PerformanceSourceService sources = sourceService();
        var item = new com.matjari.dto.response.PerformanceSourceDtos.SourceItem(1L, "melon", "멜론티켓", "https://m", true);
        when(sources.list(p)).thenReturn(List.of(item));
        assertThat(service.get(100L, 1L).sources()).containsExactly(item);
    }
}
