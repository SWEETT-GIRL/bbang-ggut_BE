package sweetgirl.croissant.imagesync.service;

import java.util.UUID;

import org.springframework.stereotype.Service;

import lombok.RequiredArgsConstructor;
import sweetgirl.croissant.imagesync.dto.MenuImageSyncResponse;
import sweetgirl.croissant.imagesync.repository.MenuImageSyncRepository;

@Service
@RequiredArgsConstructor
public class MenuImageSyncQueryService {
	private final MenuImageSyncRepository repository;

	public MenuImageSyncResponse find(UUID requestId) {
		return repository.response(requestId);
	}
}
