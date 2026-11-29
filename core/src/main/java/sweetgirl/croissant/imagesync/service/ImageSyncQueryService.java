package sweetgirl.croissant.imagesync.service;

import java.util.UUID;

import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import lombok.RequiredArgsConstructor;
import sweetgirl.croissant.imagesync.dto.ImageSyncResponseDto;
import sweetgirl.croissant.imagesync.dto.ImageSyncTarget;
import sweetgirl.croissant.imagesync.repository.ImageSyncRepository;

@Service
@Transactional(readOnly = true)
@RequiredArgsConstructor
public class ImageSyncQueryService {
	private final ImageSyncRepository repository;

	public ImageSyncResponseDto find(UUID requestId, ImageSyncTarget target) {
		ImageSyncResponseDto response = repository.response(requestId);
		if (response.targetType() != target) {
			throw new EmptyResultDataAccessException(1);
		}
		return response;
	}
}
