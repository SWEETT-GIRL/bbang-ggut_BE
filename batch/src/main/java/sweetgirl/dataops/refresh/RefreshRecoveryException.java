package sweetgirl.dataops.refresh;

import lombok.Getter;
import org.springframework.http.HttpStatus;
import sweetgirl.dataops.global.code.BaseErrorCode;
import sweetgirl.dataops.global.exception.CustomException;

public final class RefreshRecoveryException extends CustomException {
    public RefreshRecoveryException(String reason) { super(Code.REFRESH_RECOVERY_BLOCKED, reason); }

    @Getter
    private enum Code implements BaseErrorCode {
        REFRESH_RECOVERY_BLOCKED;
        private final HttpStatus httpStatus = HttpStatus.CONFLICT;
        private final String code = "REFRESH_RECOVERY_BLOCKED";
        private final String message = "이전 반영 결과와 작업 소유권을 확인할 수 없어 재수집 전환을 보류합니다.";
    }
}
