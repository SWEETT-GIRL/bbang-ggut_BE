package sweetgirl.dataops.imagesync;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;
import sweetgirl.croissant.imagesync.dto.MenuImageSyncRequest;
import sweetgirl.dataops.snapshot.parser.MenuEvidenceParser;
import sweetgirl.dataops.snapshot.parser.MenuStructureProfile;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.MissingNode;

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
            if (!matches(root.getKey(), externalId)) continue;
            for (Map.Entry<String, JsonNode> field : resolve(payload, root.getValue()).properties()) {
                MenuStructureProfile.Container container = evidenceParser.structureProfile().container(field.getKey());
                if (container == null) continue;
                JsonNode items = resolve(payload, container.items(resolve(payload, field.getValue())));
                for (JsonNode item : items) menus.add(menu(resolve(payload, item)));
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
            try { sweetgirl.croissant.imagesync.ImageSourcePolicy.verify(url); }
            catch (sweetgirl.croissant.imagesync.exception.ImageSyncException.InvalidRequest invalid) { return new Menu(name, List.of(), "IMAGE_SOURCE_UNSUPPORTED"); }
            if (!urls.contains(url)) urls.add(url);
        }
        return new Menu(name, List.copyOf(urls.subList(0, Math.min(2, urls.size()))), null);
    }

    private boolean matches(String key, String externalId) {
        if (!key.startsWith("placeDetail(") || !key.endsWith(")")) return false;
        JsonNode arguments = mapper.readTree(key.substring("placeDetail(".length(), key.length() - 1));
        return externalId.equals((arguments.has("input") ? arguments.path("input") : arguments).path("id").asString());
    }

    private JsonNode resolve(JsonNode payload, JsonNode original) {
        JsonNode current = original;
        Set<String> seen = new HashSet<>();
        while (current.has("__ref")) {
            String ref = current.path("__ref").asString();
            if (seen.size() == 8 || !seen.add(ref)) return MissingNode.getInstance();
            current = payload.path(ref);
        }
        return current;
    }
}
