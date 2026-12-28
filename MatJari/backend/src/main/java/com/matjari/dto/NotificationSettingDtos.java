package com.matjari.dto;

import com.matjari.dto.request.AuthInputNormalizer;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/** 알림 설정 API(GET·PATCH /api/users/me/notification-settings) 요청·응답. */
public final class NotificationSettingDtos {

    private NotificationSettingDtos() {
    }

    /** PATCH 본문. null 이면 400 emailEnabled. */
    public record UpdateRequest(@NotNull(message = "emailEnabled를 입력해주세요.") Boolean emailEnabled) {
    }

    /**
     * emailAvailable=false 면 자리표시 이메일(소셜 가입) 계정이라 메일을 받을 수 없다(emailEnabled 값과 무관하게 발송하지 않는다).
     * 이메일 확인 API 에 받을 주소를 보내 등록하면 true 가 된다.
     * emailVerified=false 면 이메일 소유가 확인되지 않아 알림 메일이 나가지 않는다(이메일 확인 API 로 인증하면 true).
     */
    public record Response(boolean emailEnabled, boolean emailAvailable, boolean emailVerified) {
    }

    /** POST /api/users/me/email-verification/confirm 본문. 코드가 비어 있거나 형식이 틀리면 400 code. email 은 이메일이 없는 소셜 가입자만 보낸다(코드를 받은 주소). */
    public record ConfirmRequest(
            String code,
            @Email(message = "올바른 이메일 형식이 아닙니다.")
            @Size(max = 100, message = "이메일은 100자 이하로 입력해주세요.")
            String email) {
        public ConfirmRequest {
            email = email == null ? null : AuthInputNormalizer.normalizeEmail(email);
        }
    }
}
