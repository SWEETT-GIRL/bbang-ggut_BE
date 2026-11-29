package sweetgirl.croissant.imagesync.service;

import org.springframework.stereotype.Service;

import lombok.RequiredArgsConstructor;
import sweetgirl.croissant.imagesync.dto.MenuImageSyncRequest;
import sweetgirl.croissant.imagesync.dto.MenuImageSyncResponse;
import sweetgirl.croissant.imagesync.repository.MenuImageSyncRepository;

@Service
@RequiredArgsConstructor
public class MenuImageSyncCommandService {
	private final MenuImageSyncRepository repository;

	public MenuImageSyncResponse accept(MenuImageSyncRequest request) {
		return repository.accept(request);
	}
}
