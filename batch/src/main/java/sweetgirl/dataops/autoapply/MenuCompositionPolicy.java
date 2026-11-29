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
	private final Pattern strongSeparator = Pattern.compile(MenuProductTerms.pattern("compositionStrongSeparator"));
	private final Pattern servingSignal = Pattern.compile(MenuProductTerms.pattern("compositionServingSignal"));
	private final Pattern ingredientSuffix = Pattern.compile(MenuProductTerms.pattern("compositionIngredientSuffix"));
	private final Pattern drinkQuantity = Pattern.compile(MenuProductTerms.pattern("compositionDrinkServingQuantity"));

	public boolean isMixed(String name, String description, Set<String> groups) {
		if (groups.stream().map(this::normalize).map(group -> group.replaceAll("\\s+", ""))
			.anyMatch(MenuProductTerms.words("mixedGroups")::contains)) return true;
		boolean explicitServing = servingSignal.matcher(normalize(name + " " + description)).find();
		for (String evidence : List.of(name, description)) {
			String normalized = normalize(evidence);
			if (context.matcher(normalized).find()) continue;
			// 쉼표·슬래시는 재료 목록에도 쓰이므로 세트나 제공 수량의 근거가 필요하다.
			if (!explicitServing && !strongSeparator.matcher(normalized).find()) continue;
			String[] components = separator.split(normalized);
			if (components.length < 2) continue;
			boolean dessert = false;
			boolean drink = false;
			for (String component : components) {
				int dessertEnd = lastEnd(component, desserts);
				int drinkEnd = lastEnd(component, drinks);
				if (ingredient(component, Math.max(dessertEnd, drinkEnd))) continue;
				boolean servedDrink = drinkEnd >= 0 && drinkQuantity.matcher(component).find();
				dessert |= !servedDrink && dessertEnd >= 0 && dessertEnd > drinkEnd;
				drink |= servedDrink || drinkEnd >= 0 && drinkEnd >= dessertEnd;
			}
			if (dessert && drink) return true;
		}
		return false;
	}

	public boolean hasDrink(String value) { return lastEnd(normalize(value), drinks) >= 0; }

	private boolean ingredient(String component, int productEnd) {
		if (drinkQuantity.matcher(component).find()) return false;
		return MenuProductTerms.words("compositionIngredientOnly").contains(component.strip())
			|| productEnd >= 0 && ingredientSuffix.matcher(component.substring(productEnd)).find();
	}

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
