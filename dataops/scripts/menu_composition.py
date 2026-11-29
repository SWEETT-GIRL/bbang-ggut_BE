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
    for evidence in (name, description or ''):
        normalized = normalize(evidence)
        if re.search(TERMS['compositionContext'], normalized):
            continue
        components = re.split(TERMS['compositionSeparator'], normalized)
        if len(components) < 2:
            continue
        ends = [(last_end(component, DESSERTS), last_end(component, DRINKS)) for component in components]
        if any(dessert >= 0 and dessert > drink for dessert, drink in ends) and any(
                drink >= 0 and drink >= dessert for dessert, drink in ends):
            return True
    return False
