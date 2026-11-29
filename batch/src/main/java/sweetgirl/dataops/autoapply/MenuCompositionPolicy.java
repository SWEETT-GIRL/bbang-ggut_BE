package sweetgirl.dataops.autoapply;

import java.text.Normalizer;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import sweetgirl.dataops.reconcile.policy.MenuProductTerms;

public final class MenuCompositionPolicy {
	private final List<String> drinks = Stream.concat(MenuProductTerms.beverages().stream(),
		MenuProductTerms.words("compositionExtraDrinks").stream()).toList();
	private final List<String> desserts = Stream.concat(MenuProductTerms.desserts().stream(),
		MenuProductTerms.words("compositionExtraDesserts").stream()).toList();
	private final Pattern separator = Pattern.compile(MenuProductTerms.pattern("compositionSeparator"));
	private final Pattern context = Pattern.compile(MenuProductTerms.pattern("compositionContext"));

	public boolean isMixed(String name, String description, Set<String> groups) {
		if (groups.stream().map(this::normalize).map(group -> group.replaceAll("\\s+", ""))
			.anyMatch(MenuProductTerms.words("mixedGroups")::contains)) return true;
		for (String evidence : List.of(name, description)) {
			String normalized = normalize(evidence);
			if (context.matcher(normalized).find()) continue;
			String[] components = separator.split(normalized);
			if (components.length < 2) continue;
			boolean dessert = false;
			boolean drink = false;
			for (String component : components) {
				int dessertEnd = lastEnd(component, desserts);
				int drinkEnd = lastEnd(component, drinks);
				dessert |= dessertEnd >= 0 && dessertEnd > drinkEnd;
				drink |= drinkEnd >= 0 && drinkEnd >= dessertEnd;
			}
			if (dessert && drink) return true;
		}
		return false;
	}

	public boolean hasDrink(String value) { return lastEnd(normalize(value), drinks) >= 0; }

	private int lastEnd(String value, List<String> words) {
		int last = -1;
		for (String word : words) {
			int index = value.lastIndexOf(word);
			if (index >= 0) last = Math.max(last, index + word.length());
		}
		return last;
	}

	private String normalize(String value) { return Normalizer.normalize(value, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT); }
}
