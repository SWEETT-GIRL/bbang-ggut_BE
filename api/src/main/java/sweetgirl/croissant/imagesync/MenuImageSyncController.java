package sweetgirl.croissant.imagesync;

import java.util.UUID;

import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import sweetgirl.croissant.imagesync.dto.ImageSyncTarget;
import sweetgirl.croissant.imagesync.dto.MenuImageSyncRequest;
import sweetgirl.croissant.imagesync.dto.MenuImageSyncResponse;
import sweetgirl.croissant.imagesync.exception.ImageSyncException;
import sweetgirl.croissant.imagesync.service.ImageSyncCommandService;
import sweetgirl.croissant.imagesync.service.ImageSyncQueryService;

@Tag(name = "[Admin] 배치 메뉴 이미지 동기화")
@RestController
@RequestMapping(MenuImageSyncFilter.PATH)
@RequiredArgsConstructor
public class MenuImageSyncController {
	private final ImageSyncCommandService commands;
	private final ImageSyncQueryService queries;

	@Operation(summary = "검증된 메뉴 이미지 변경 요청 접수")
	@PostMapping
	public ResponseEntity<MenuImageSyncResponse> accept(@Valid @RequestBody MenuImageSyncRequest request) {
		return ResponseEntity.accepted().body(MenuImageSyncResponse.from(commands.accept(request.toDto())));
	}

	@Operation(summary = "이미지 처리 및 이전 파일 정리 결과 조회")
	@GetMapping("/{requestId}")
	public MenuImageSyncResponse find(@PathVariable UUID requestId) {
		return MenuImageSyncResponse.from(queries.find(requestId, ImageSyncTarget.MENU));
	}

	@ExceptionHandler(ImageSyncException.Conflict.class)
	public ResponseEntity<Void> conflict() {
		return ResponseEntity.status(409).build();
	}

	@ExceptionHandler(ImageSyncException.InvalidRequest.class)
	public ResponseEntity<Void> invalid() {
		return ResponseEntity.badRequest().build();
	}

	@ExceptionHandler(EmptyResultDataAccessException.class)
	public ResponseEntity<Void> missing() {
		return ResponseEntity.notFound().build();
	}
}
