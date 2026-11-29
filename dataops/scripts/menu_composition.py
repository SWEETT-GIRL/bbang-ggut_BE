"""Java 자동 반영과 같은 어휘로 명시적인 빵·음료 구성을 검사한다."""
import json
from pathlib import Path
import re
import unicodedata

TERMS = json.loads((Path(__file__).resolve().parents[1] / 'reference/menu-product-terms.json').read_text())
DRINKS = TERMS['beverageTypes'] + TERMS['compositionExtraDrinks']
DESSERTS = TERMS['dessertTypes'] + TERMS['compositionExtraDesserts']


def normalize(value):
    return unicodedata.normalize('NFKC', value).lower()


def last_end(value, words):
    return max((value.rfind(word) + len(word) for word in words if word in value), default=-1)


def mixed_set(name, description, groups):
    if any(re.sub(r'\s+', '', normalize(group)) in TERMS['mixedGroups'] for group in groups):
        return True
    explicit_serving = re.search(TERMS['compositionServingSignal'], normalize(name + ' ' + (description or '')))
    for evidence in (name, description or ''):
        normalized = normalize(evidence)
        if re.search(TERMS['compositionContext'], normalized):
            continue
        if not explicit_serving and not re.search(TERMS['compositionStrongSeparator'], normalized):
            continue
        components = re.split(TERMS['compositionSeparator'], normalized)
        if len(components) < 2:
            continue
        dessert_found = drink_found = False
        for component in components:
            dessert, drink = last_end(component, DESSERTS), last_end(component, DRINKS)
            product_end = max(dessert, drink)
            ingredient = component.strip() in TERMS['compositionIngredientOnly'] or (product_end >= 0 and re.search(
                TERMS['compositionIngredientSuffix'], component[product_end:]))
            if ingredient and not re.search(TERMS['compositionDrinkServingQuantity'], component):
                continue
            served_drink = drink >= 0 and re.search(TERMS['compositionDrinkServingQuantity'], component)
            dessert_found |= not served_drink and dessert >= 0 and dessert > drink
            drink_found |= bool(served_drink) or drink >= 0 and drink >= dessert
        if dessert_found and drink_found:
            return True
    return False
