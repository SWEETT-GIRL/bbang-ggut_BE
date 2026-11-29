package sweetgirl.dataops.reconcile.policy;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** 등록 도구와 자동 반영이 동일한 상품 어휘를 사용한다. */
public final class MenuProductTerms {

	private static final String DEFINITION = load();
	private static final JsonNode TERMS = new ObjectMapper().readTree(DEFINITION);

	private MenuProductTerms() {}

	private static String load() {
		try (InputStream input = MenuProductTerms.class.getResourceAsStream("/dataops/menu-product-terms.json")) {
			if (input == null) throw new IllegalStateException("Menu product terms missing");
			return new String(input.readAllBytes(), StandardCharsets.UTF_8);
		} catch (IOException failure) {
			throw new IllegalStateException("Cannot read menu product terms", failure);
		}
	}

	public static String definition() { return DEFINITION; }
	public static String pattern(String key) { return TERMS.required(key).asString(); }
	public static List<String> beverages() { return words("beverageTypes"); }
	public static List<String> desserts() { return words("dessertTypes"); }
	public static List<String> words(String key) {
		List<String> words = new ArrayList<>();
		for (JsonNode word : TERMS.required(key)) words.add(word.asString());
		return List.copyOf(words);
	}
}
