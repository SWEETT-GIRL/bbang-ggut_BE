package sweetgirl.dataops.serving.dto;

import java.time.LocalDateTime;

/** 원본의 메뉴와 대조한 운영 행이 쓰기 직전에도 같은지 확인한다. */
public record MenuPriceRevision(long menuId, String name, LocalDateTime updatedAt) {
}
