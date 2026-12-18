package com.matjari.controller;

import com.matjari.dto.request.PerformanceCreateRequest;
import com.matjari.dto.response.PageResponse;
import com.matjari.dto.response.PerformanceDetailResponse;
import com.matjari.dto.response.PerformanceLookupResponse;
import com.matjari.dto.response.PerformancePreviewResponse;
import com.matjari.dto.response.PerformanceSummaryResponse;
import com.matjari.dto.response.PerformanceZonesResponse;
import com.matjari.security.AuthUserPrincipal;
import com.matjari.dto.response.PerformanceSourceDtos;
import com.matjari.service.PerformanceService;
import com.matjari.service.PerformanceSourceService;
import com.matjari.service.linkinfo.PerformancePreviewService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDateTime;

/**
 * 공연 API (FR-02): 목록·링크 조회·상세·등록만 제공한다. 모두 로그인 필요 (SecurityConfig anyRequest().authenticated()).
 * 공연·회차는 등록 후 사용자가 수정·삭제할 수 없다 (제목·공연장 변경은 관리자 승인 수정 제안으로만, PerformanceEditProposalController).
 */
@RestController
@RequestMapping("/api/performances")
@RequiredArgsConstructor
public class PerformanceController {

    private final PerformanceService performanceService;
    private final PerformancePreviewService previewService;
    private final PerformanceSourceService sourceService;

    /** 목록. asOf("yyyy-MM-ddTHH:mm", 선택): 페이지를 넘기는 동안 정렬 기준 시각 고정. 형식 오류는 400. includeEnded: 끝난 공연도 함께(기본 false). */
    @GetMapping
    public PageResponse<PerformanceSummaryResponse> search(
            @RequestParam(required = false) String query,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size,
            @RequestParam(required = false) @DateTimeFormat(pattern = "yyyy-MM-dd'T'HH:mm") LocalDateTime asOf,
            @RequestParam(defaultValue = "false") boolean includeEnded) {
        return performanceService.search(query, page, size, asOf, includeEnded);
    }

    /** 링크로 기존 공연 조회 — {exists, performanceId|null}. */
    @GetMapping("/lookup")
    public PerformanceLookupResponse lookup(@RequestParam String sourceUrl) {
        return performanceService.lookup(sourceUrl);
    }

    /**
     * 같은 공연 후보 찾기(V32): 링크 미리보기로 읽은 제목·공연장·기간으로, 공연장이 같고 회차 기간이 겹치는 공연을 최대 3개.
     * 이미 그 링크가 등록돼 있으면 existingPerformanceId. 형식 오류 400, 미리보기 속도 제한 429 PREVIEW_RATE_LIMITED(미리보기와 같은 제한).
     */
    @GetMapping("/similar")
    public PerformanceSourceDtos.SimilarResponse similar(@RequestParam String sourceUrl,
                                                         @AuthenticationPrincipal AuthUserPrincipal principal) {
        return sourceService.similar(principal.userId(), sourceUrl);
    }

    /**
     * 공연에 예매처 링크 추가(일반 사용자 가능). 새로 달면 201, 이미 이 공연에 달려 있으면 멱등 200, 응답 {sources}.
     * 400 sourceUrl(형식·미지원 사이트), 404, 409 SOURCE_ALREADY_REGISTERED(+performanceId)·PERFORMANCE_HIDDEN,
     * 422 SOURCE_NOT_SAME_PERFORMANCE·SOURCE_LIMIT_REACHED(공연당 6개).
     */
    @PostMapping("/{id}/sources")
    public ResponseEntity<PerformanceSourceDtos.SourcesResponse> addSource(
            @PathVariable Long id, @Valid @RequestBody SourceAddRequest request,
            @AuthenticationPrincipal AuthUserPrincipal principal) {
        PerformanceSourceService.AddResult result = sourceService.addByUser(principal.userId(), id, request.sourceUrl());
        return ResponseEntity.status(result.created() ? HttpStatus.CREATED : HttpStatus.OK)
                .body(new PerformanceSourceDtos.SourcesResponse(result.sources()));
    }

    /** 링크 추가 요청 본문. */
    public record SourceAddRequest(
            @NotBlank(message = "티켓팅 링크를 입력해주세요.")
            @Size(max = 2048, message = "티켓팅 링크는 2048자 이하로 입력해주세요.")
            String sourceUrl) {}

    /**
     * 링크 페이지의 공개 HTML에서 제목·공연장·기간 미리보기 (회차 시각은 읽을 수 없다). 항상 200 + status,
     * 형식 오류 400, 사용자당 분당 10회 초과 429 PREVIEW_RATE_LIMITED. 요청 URL은 서버 고정 템플릿뿐이다.
     */
    @GetMapping("/preview")
    public PerformancePreviewResponse preview(@RequestParam String sourceUrl,
                                              @AuthenticationPrincipal AuthUserPrincipal principal) {
        return previewService.preview(principal.userId(), sourceUrl);
    }

    /**
     * 공연 상세용 포스터 이미지 주소 {posterUrl|null}. 서버는 링크 페이지에서 주소 문자열만 읽고 이미지는 브라우저가 원 사이트에서 직접 불러온다.
     * 못 읽거나 제한에 걸리거나 스위치(matjari.poster.enabled)가 꺼져 있으면 posterUrl=null.
     */
    @GetMapping("/{id}/poster")
    public java.util.Map<String, String> poster(@PathVariable Long id,
                                                @AuthenticationPrincipal AuthUserPrincipal principal) {
        PerformanceDetailResponse detail = performanceService.get(id, principal.userId());
        java.util.Map<String, String> body = new java.util.LinkedHashMap<>();
        body.put("posterUrl", previewService.poster(principal.userId(), detail.sourceUrl()));
        return body;
    }

    /** 공연의 구역 목록(이름·모양, sortOrder 순)과 좌석표 비율. 구역이 없으면 zones=[]. 없는 공연은 404. */
    @GetMapping("/{id}/zones")
    public PerformanceZonesResponse zones(@PathVariable Long id) {
        return performanceService.getZones(id);
    }

    @GetMapping("/{id}")
    public PerformanceDetailResponse get(@PathVariable Long id,
                                         @AuthenticationPrincipal AuthUserPrincipal principal) {
        return performanceService.get(id, principal.userId());
    }

    /** 201 + 상세. 같은 링크의 공연이 있으면 409 {"message":"이미 등록된 공연입니다.","performanceId":N}. ticket 없음은 관리자만 허용(아니면 400 ticket). */
    @PostMapping
    public ResponseEntity<PerformanceDetailResponse> create(@Valid @RequestBody PerformanceCreateRequest request,
                                                            @AuthenticationPrincipal AuthUserPrincipal principal) {
        // 일반 사용자는 티켓과 함께만 공연을 등록한다. 관리자는 티켓 없이 등록할 수 있다(사용자 지시 2026-10-22)
        if (request.ticket() == null && !principal.isAdmin()) {
            throw new com.matjari.exception.FieldValidationException("ticket", "내 티켓 정보를 입력해주세요.");
        }
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(performanceService.create(principal.userId(), request, principal.isAdmin()));
    }
}
