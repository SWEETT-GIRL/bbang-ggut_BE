package sweetgirl.dataops.imagesync;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;
import sweetgirl.croissant.imagesync.ImageSourcePolicy;
import sweetgirl.croissant.imagesync.exception.ImageSyncException;
import sweetgirl.dataops.snapshot.parser.MenuEvidenceParser;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Component
@RequiredArgsConstructor
public class StoreImageEvidence {
    public record Evidence(List<String> urls, boolean complete, String hold) {}
    private final MenuEvidenceParser verifier;
    private final ObjectMapper mapper;

    public Evidence parse(JsonNode payload, String externalId) {
        if (!verifier.parse(payload, externalId).identityVerified()) return held("STORE_IDENTITY_UNVERIFIED");
        if (payload.has("errors") && !payload.path("errors").isEmpty()) return held("IMAGE_STRUCTURE_CHANGED");
        for (Map.Entry<String,JsonNode> root : payload.path("ROOT_QUERY").properties()) {
            if (ImagePayload.matches(root.getKey(), externalId, mapper)) {
                return photos(payload, ImagePayload.resolve(payload, root.getValue()).path("topPhotos"));
            }
        }
        return held("STORE_IDENTITY_UNVERIFIED");
    }

    private Evidence photos(JsonNode payload, JsonNode source) {
        if (source.isMissingNode() || source.isNull()) return held("IMAGE_NOT_PROVIDED");
        JsonNode container = ImagePayload.resolve(payload, source);
        JsonNode items = ImagePayload.resolve(payload, container.path("items"));
        if (!"PlaceDetailTopPhotos".equals(container.path("__typename").asString()) || !items.isArray()
                || container.has("errors")) return held("IMAGE_STRUCTURE_CHANGED");
        JsonNode total = container.path("total");
        boolean complete = total.isIntegralNumber() && total.asLong(-1) == items.size()
            && !container.path("hasNextPage").asBoolean(false)
            && !ImagePayload.resolve(payload, container.path("pageInfo")).path("hasNextPage").asBoolean(false);
        List<String> urls = new ArrayList<>();
        Set<String> identities = new HashSet<>();
        for (JsonNode item : items) {
            JsonNode photo = ImagePayload.resolve(payload, item);
            if (!"PlaceDetailTopPhotoItem".equals(photo.path("__typename").asString())
                    || photo.path("id").asString("").isBlank() || !identities.add(photo.path("id").asString())
                    || photo.path("mediaSource").asString("").isBlank() || photo.path("mediaFormat").asString("").isBlank()) {
                return held("IMAGE_STRUCTURE_CHANGED");
            }
            if (!"business".equals(photo.path("mediaSource").asString()) || !"image".equals(photo.path("mediaFormat").asString())) continue;
            String url = photo.path("originalUrl").asString(null);
            try { ImageSourcePolicy.verify(url); }
            catch (ImageSyncException.InvalidRequest invalid) { return held("IMAGE_SOURCE_UNSUPPORTED"); }
            if (!urls.contains(url)) urls.add(url);
        }
        if (!complete && urls.isEmpty()) return held("STORE_IMAGE_LIST_PARTIAL");
        return new Evidence(List.copyOf(urls.subList(0, Math.min(5,urls.size()))), complete, null);
    }

    private Evidence held(String reason) { return new Evidence(List.of(), false, reason); }
}
