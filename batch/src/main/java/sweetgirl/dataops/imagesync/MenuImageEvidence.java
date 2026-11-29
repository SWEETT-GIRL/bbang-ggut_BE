package sweetgirl.dataops.imagesync;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;
import sweetgirl.croissant.imagesync.ImageSourcePolicy;
import sweetgirl.dataops.snapshot.parser.MenuEvidenceParser;
import sweetgirl.dataops.snapshot.parser.MenuStructureProfile;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Component
@RequiredArgsConstructor
public class MenuImageEvidence {
    public record Menu(String name, List<String> urls, String hold) {}
    public record Evidence(boolean complete, List<Menu> menus) {}
    private final MenuEvidenceParser evidenceParser;
    private final ObjectMapper mapper;

    public Evidence parse(JsonNode payload, String externalId) {
        MenuEvidenceParser.Evidence verified = evidenceParser.parse(payload, externalId);
        if (!verified.identityVerified() || !verified.menuComplete()) return new Evidence(false, List.of());
        List<Menu> menus = new ArrayList<>();
        for (Map.Entry<String, JsonNode> root : payload.path("ROOT_QUERY").properties()) {
            if (!ImagePayload.matches(root.getKey(), externalId, mapper)) continue;
            for (Map.Entry<String, JsonNode> field : ImagePayload.resolve(payload, root.getValue()).properties()) {
                MenuStructureProfile.Container container = evidenceParser.structureProfile().container(field.getKey());
                if (container == null) continue;
                JsonNode items = ImagePayload.resolve(payload, container.items(ImagePayload.resolve(payload, field.getValue())));
                for (JsonNode item : items) menus.add(menu(ImagePayload.resolve(payload, item)));
            }
        }
        return new Evidence(true, List.copyOf(menus));
    }

    private Menu menu(JsonNode menu) {
        String name = menu.path("name").asString();
        JsonNode images = menu.path("images");
        if (images.isMissingNode() || images.isNull()) return new Menu(name, List.of(), "IMAGE_NOT_PROVIDED");
        MenuStructureProfile.Entity entity = evidenceParser.structureProfile().entity(menu.path("__typename").asString());
        if (!images.isArray() || entity == null) return new Menu(name, List.of(), "IMAGE_STRUCTURE_CHANGED");
        List<String> urls = new ArrayList<>();
        for (JsonNode image : images) {
            if (!entity.acceptsImage(image)) return new Menu(name, List.of(), "IMAGE_STRUCTURE_CHANGED");
            String url = image.isString() ? image.asString() : image.path("url").asString();
            try { ImageSourcePolicy.verify(url); }
            catch (sweetgirl.croissant.imagesync.exception.ImageSyncException.InvalidRequest invalid) { return new Menu(name, List.of(), "IMAGE_SOURCE_UNSUPPORTED"); }
            if (!urls.contains(url)) urls.add(url);
        }
        return new Menu(name, List.copyOf(urls.subList(0, Math.min(2, urls.size()))), null);
    }

}
