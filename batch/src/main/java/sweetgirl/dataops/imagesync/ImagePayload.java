package sweetgirl.dataops.imagesync;

import java.util.HashSet;
import java.util.Set;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.MissingNode;

final class ImagePayload {
    private ImagePayload() {}
    static boolean matches(String key, String externalId, ObjectMapper mapper) {
        if (!key.startsWith("placeDetail(") || !key.endsWith(")")) return false;
        try {
            JsonNode arguments = mapper.readTree(key.substring("placeDetail(".length(), key.length()-1));
            return externalId.equals((arguments.has("input") ? arguments.path("input") : arguments).path("id").asString());
        } catch (tools.jackson.core.JacksonException malformedArguments) { return false; }
    }
    static JsonNode resolve(JsonNode payload, JsonNode original) {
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
