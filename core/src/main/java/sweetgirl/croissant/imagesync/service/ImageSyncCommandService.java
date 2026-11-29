package sweetgirl.croissant.imagesync.service;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import lombok.RequiredArgsConstructor;
import sweetgirl.croissant.imagesync.dto.ImageSyncRequestDto;
import sweetgirl.croissant.imagesync.dto.ImageSyncResponseDto;
import sweetgirl.croissant.imagesync.repository.ImageSyncRepository;

@Service
@Transactional
@RequiredArgsConstructor
public class ImageSyncCommandService {
	private final ImageSyncRepository repository;

	public ImageSyncResponseDto accept(ImageSyncRequestDto request) {
		return repository.accept(request);
	}
}
