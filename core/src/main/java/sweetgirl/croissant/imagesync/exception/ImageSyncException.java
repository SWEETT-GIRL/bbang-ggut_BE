package sweetgirl.croissant.imagesync.exception;

import org.springframework.http.HttpStatus;

import sweetgirl.croissant.global.code.BaseErrorCode;
import sweetgirl.croissant.global.exception.CustomException;

public class ImageSyncException extends CustomException {
	private ImageSyncException(HttpStatus status, String code, String message) {
		super(new Code(status, code, message));
	}

	private record Code(HttpStatus httpStatus, String code, String message) implements BaseErrorCode {
		public HttpStatus getHttpStatus() {
			return httpStatus;
		}

		public String getCode() {
			return code;
		}

		public String getMessage() {
			return message;
		}
	}
	public static class InvalidRequest extends ImageSyncException {
		public InvalidRequest(String message) {
			super(HttpStatus.BAD_REQUEST, "IMAGE_SYNC_INVALID", message);
		}
	}
	public static class Conflict extends ImageSyncException {
		public Conflict(String message) {
			super(HttpStatus.CONFLICT, "IMAGE_SYNC_CONFLICT", message);
		}
	}
	public static class PermanentFailure extends RuntimeException {
		public PermanentFailure(String reason) {
			super(reason);
		}
	}
	public static class SourceChanged extends PermanentFailure {
		public SourceChanged() {
			super("SOURCE_CHANGED_DURING_RETRY");
		}
	}
}
