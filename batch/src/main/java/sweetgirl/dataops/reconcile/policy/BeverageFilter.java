package sweetgirl.dataops.reconcile.policy;

import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

import org.springframework.stereotype.Component;

/**
 * 메뉴 제외 필터 — 서비스는 베이커리·디저트만 등록한다 (병합 정책 5장). 음료 + 비디저트(식사·비식품) 제외.
 *
 * 핵심 원리 (2026-08-12 재설계): 메뉴명 분류의 신호는 "맛"이 아니라 **마지막에 등장하는 제품 타입 단어**다.
 *  - "초콜릿라떼" → 끝 제품어가 '라떼'(음료) → 제외   ("초콜릿"은 맛)
 *  - "초콜릿 쿠키" → 끝 제품어가 '쿠키'(디저트) → 통과
 *  - "커피번"     → 끝 제품어가 '번'(빵) → 통과       ("커피"는 맛)
 *
 * 2026-08-13 확장 — menuadd 표본 40곳 실검수 누수 반영 (matching/menuadd_sample_judgments.jsonl):
 *  - 어휘 보강: 티·차·전통음료(수정과·식혜·뱅쇼)·원두 상품(드립·브루잉·산지명)·캔음료, 식사류(파스타)·비식품(포장박스) 신설
 *  - 위치 비교를 매치 **끝 위치** 기준으로 변경 — 짧은 단어가 긴 단어와 같은 위치에서 이기는 오류 방지
 *  - **끝단어 전용 토큰** 신설 — 짧은 토큰(티·차·우유 등)은 이름 끝에서만 판정해 오폭 방지
 *    (티→티라미수·티그레, 우유→인절미우유빙수, 밀크→밀크롤케이크, 말차→말차클래식).
 *    수량·단위 괄호는 층별로 벗기며 검사: "쑥 우유(300ml)" → "쑥 우유" → 제외, "(슬림캔)" 은 괄호 안도 검사
 *
 * 판정:
 *  1. 배민 그룹명 — 실측상 COFFEE·에이드·TEA 등 명시적으로 갈려 가장 정확 → 있으면 그룹으로 판정
 *  2. 메뉴명의 마지막 제외어(음료·식사·비식품) vs 디저트어 — 끝 위치가 뒤인 쪽이 제품 타입
 *  3. 끝단어 전용 토큰 — 단 디저트어로 끝나면 통과가 우선 (비스코티·우유식빵 보호)
 *
 * 알려진 한계: 시그니처 음료명(포레스트아일랜드)·비식품 소품(곰돌이초)은 어휘로 못 잡는다 — 표본 검수로 커버.
 */
@Component
public class BeverageFilter {
	public static final String DESCRIPTION_DRINK_REASON = "DESCRIPTION_DRINK_END";

	/** 음료 제품 타입어 (맛이 아니라 무엇인지) — 위치 무관 */
	private static final List<String> BEVERAGE_TYPE = MenuProductTerms.beverages();

	/** 식사·비식품 타입어 — 음료와 동일하게 끝 위치 비교로 제외 (2026-08-13 신설) */
	private static final List<String> NON_DESSERT_TYPE = List.of(
		"파스타", "스파게티", "리조또", "리소토", "떡볶이", "밀키트", "포장박스", "문의", "상차림",
		// 2026-08-13 2차 — 청류(잼·시럽)·소품·클래스 상품
		"수제청", "과일청", "생강청", "레몬청", "유자청", "자몽청",
		"캔들", "비누", "클래스", "원데이",
		// 2026-09-19 식사 확장 (dataops #11) — 5~7월 초기 적재분에 남아 있던 식사 메뉴(운영 2만 7천여 건). 끝 위치 비교라
		// 피자빵·치킨 샌드위치·에그 샐러드 크루아상처럼 빵·디저트어가 더 뒤에서 끝나면 통과한다.
		// 넣지 않은 것: 도시락(도시락 케이크·약식 도시락), 카레(빨미카레), 라면(라면땅) — 운영 표본에서 빵집 상품을 잡았다
		"샐러드", "피자", "볶음밥", "덮밥", "비빔밥", "김밥", "주먹밥", "오므라이스", "필라프", "포케",
		"치킨", "버거", "스테이크", "감자튀김", "만두", "돈까스", "돈가스", "국밥", "우동",
		"까르보나라", "감바스", "그라탕", "그라탱", "나쵸", "타코야끼", "브런치");

	/**
	 * 끝단어 전용 식사 토큰 — 이름 "끝"에서만 판정 (2026-09-19). 위치 무관으로 매칭하면 스프링클·스프레드가 걸린다.
	 */
	private static final List<String> NON_DESSERT_SUFFIX_ONLY = List.of("스프", "수프");

	/** 디저트·빵 제품 타입어 */
	private static final List<String> DESSERT_TYPE = MenuProductTerms.desserts();

	/**
	 * 끝단어 전용 음료 토큰 — 이름 "끝"에서만 판정. 위치 무관으로 매칭하면 오폭이 크다
	 * (얼그레이→"얼그레이 밀푀유", 말차→"말차클래식", 콜라→"뺑오쇼콜라"는 디저트).
	 */
	private static final List<String> BEVERAGE_SUFFIX_ONLY = List.of(
		"티", "차", "말차", "우유", "밀크", "캔", "칡", "tea",
		"얼그레이", "페퍼민트", "캐모마일", "루이보스",
		// 2026-08-13 2차
		"콜라", "음료", "요구르트", "우롱", "라씨", "에일", "그린티");

	private static final Set<String> GROUP_EXACT = Set.of("티", "차", "ade", "tea");
	private static final List<String> GROUP_CONTAINS = List.of(
		"커피", "coffee", "음료", "beverage", "드링크", "drink", "에이드", "스무디", "smoothie",
		"라떼", "latte", "주스", "juice", "쥬스", "프라페", "쉐이크", "shake", "논커피", "non coffee");

	/** 이름 끝 검사 전 제거할 꼬리 문자 (닫는 괄호는 괄호 층 처리를 위해 남긴다) */
	private static final String TRAILING_NOISE = " \t.,-_~!/&+*·]";
	/** A flavor after an explicit product is not a second product (버터바 말차, 쿠키 얼그레이). */
	private static final java.util.regex.Pattern DESSERT_FLAVOR_SUFFIX = java.util.regex.Pattern.compile(
		"\\s*(?:[-:/]\\s*)?(말차|녹차|얼그레이|초코|초콜릿|바닐라|딸기|레몬|흑임자)(?:맛)?\\s*");
	private static final java.util.regex.Pattern POKE = java.util.regex.Pattern.compile(
		"포케|(?<![a-z])poke(?![a-z])", java.util.regex.Pattern.CASE_INSENSITIVE);
	private static final java.util.regex.Pattern POKE_CAKE = java.util.regex.Pattern.compile(
		"(?<![a-z])poke[\\s-]+cakes?(?![a-z])", java.util.regex.Pattern.CASE_INSENSITIVE);
	private static final java.util.regex.Pattern PAREN_CONTENT = java.util.regex.Pattern.compile("\\(([^()]*)\\)");
	/** 포장 상자만 명시한 단품을 제외한다. 쿠키 선물박스처럼 내용물이 있는 상품명은 여기서 판정하지 않는다. */
	private static final java.util.regex.Pattern PACKAGING_ONLY = java.util.regex.Pattern.compile(
		"(?:패키지|선물)\\s*박스(?:\\s*\\(\\s*(?:패키지|선물)\\s*박스\\s*\\))?");
	private static final java.util.regex.Pattern DESCRIPTION_DRINK_END = java.util.regex.Pattern.compile(
		"(?:라떼|라테|슈페너|슈패너)(?:입니다|이에요|예요)?[.!。]*$");
	private static final java.util.regex.Pattern DESCRIPTION_CONTEXT = java.util.regex.Pattern.compile(
		"아닌|아니|않|없|제외|비교|보다|처럼|같은|함께|같이|곁들|어울|페어링|궁합|잘\\s*맞|추천|조합|짝꿍|세트|구성|[+&/]");
	private static final List<String> DESCRIPTION_PROTECTED_DESSERTS = List.of(
		"테린느", "테린", "바스크치즈", "크림브륄레", "크렘브륄레", "크림브룰레", "크렘브룰레", "판나코타", "파나코타");

	/** Poke meals are excluded; the distinct "poke cake" product is not a meal signal. */
	public boolean isPoke(String menuName) {
		return menuName != null && POKE.matcher(POKE_CAKE.matcher(menuName).replaceAll(" ")).find();
	}

	/**
	 * 용량 표기(350ml·1리터·1L)·테이크아웃 표기 — 병입 음료/보틀 신호 (2026-08-14 실측 354+14건 전량 음료).
	 * 위치 무관 매치 시 즉시 제외 — 끝단어 비교보다 우선한다 (사용자 정책 확정).
	 */
	private static final java.util.regex.Pattern VOLUME_OR_TAKEOUT = java.util.regex.Pattern.compile(
		"\\d+(\\.\\d+)?\\s*(ml|리터|l\\b)|take\\s*-?\\s*out|테이크\\s*아웃");

	/** 신규 후보의 모호한 이름에만 설명 끝의 완제품명을 보조 근거로 쓴다. */
	public boolean isExcluded(String menuName, String groupName, String description) {
		return newMenuExclusionReason(menuName, groupName, description).isPresent();
	}

	/** 신규 후보 제외 근거를 호출자에게 돌려줘 설명 추론이 조용히 누락되지 않게 한다. */
	public Optional<String> newMenuExclusionReason(String menuName, String groupName, String description) {
		if (isExcluded(menuName, groupName)) return Optional.of("NAME_OR_GROUP");
		if (menuName == null) return Optional.empty();
		if (PACKAGING_ONLY.matcher(menuName.toLowerCase(Locale.ROOT).strip()).matches()) return Optional.of("PACKAGING_ONLY");
		if (description == null || description.isBlank()) return Optional.empty();
		// 괄호 안의 상품 구성도 설명 추론보다 먼저 보존한다.
		String name = menuName.toLowerCase(Locale.ROOT);
		if (lastEndOfAny(name, DESSERT_TYPE) >= 0
			|| lastEndOfAny(name.replaceAll("\\s+", ""), DESCRIPTION_PROTECTED_DESSERTS) >= 0) return Optional.empty();
		String explanation = description.strip();
		// 추천 음료·비교·부정·세트 구성은 이 메뉴 자체가 음료라는 근거가 아니다.
		if (DESCRIPTION_CONTEXT.matcher(explanation).find()) return Optional.empty();
		return DESCRIPTION_DRINK_END.matcher(explanation).find() ? Optional.of(DESCRIPTION_DRINK_REASON) : Optional.empty();
	}

	private static final String BEVERAGE_OPTION = "(?:only\\s+)?(?:iced?|hot)|아이스|핫|s|m|l|r|small|medium|large|regular|tall|grande|venti|\\d+(?:\\.\\d+)?\\s*(?:ml|l|oz)";
	private static final Pattern BEVERAGE_OPTION_GROUP = Pattern.compile(
		"\\(\\s*(?:" + BEVERAGE_OPTION + ")(?:[\\s/,]+(?:" + BEVERAGE_OPTION + "))*\\s*\\)");
	private static final Pattern BEVERAGE_OPTION_SUFFIX = Pattern.compile(
		"(?:\\s+(?:" + BEVERAGE_OPTION + "))+$");

	/** 기존 메뉴의 갱신 제외는 그룹이나 용량만으로 판단하지 않는다. */
	public Optional<String> clearBeverageReason(String menuName, String description) {
		if (menuName == null) return Optional.empty();
		String original = menuName.toLowerCase(Locale.ROOT).strip();
		// 괄호 속 상품명도 보호하고, 뜻을 모르는 접미어는 음료라고 단정하지 않는다.
		if (lastEndOfAny(original, DESSERT_TYPE) >= 0
			|| lastEndOfAny(original.replaceAll("\\s+", ""), DESCRIPTION_PROTECTED_DESSERTS) >= 0) return Optional.empty();
		String name = BEVERAGE_OPTION_GROUP.matcher(original).replaceAll(" ").strip();
		if (name.contains("(") || name.contains(")")) return Optional.empty();
		name = BEVERAGE_OPTION_SUFFIX.matcher(name).replaceFirst("").strip();
		int drink = lastEndOfAny(name, BEVERAGE_TYPE);
		if (drink > 0 && drink == name.length() && isExcluded(menuName, null)
			&& !DESCRIPTION_CONTEXT.matcher(name).find()) return Optional.of("BEVERAGE_NAME");
		return newMenuExclusionReason(menuName, null, description)
			.filter(DESCRIPTION_DRINK_REASON::equals);
	}

	public boolean isExcluded(String menuName, String groupName) {
		if (isPoke(menuName)) return true;
		// 1. 배민 그룹명 — 가장 정확
		if (groupName != null) {
			String group = groupName.toLowerCase(Locale.ROOT).strip();
			if (GROUP_EXACT.contains(group) || GROUP_CONTAINS.stream().anyMatch(group::contains)) {
				return true;
			}
		}
		if (menuName == null) {
			return false;
		}
		String name = menuName.toLowerCase(Locale.ROOT);

		if (VOLUME_OR_TAKEOUT.matcher(name).find()) {
			return true;
		}

		// 2. 마지막 제외어 vs 디저트어 — 매치 "끝" 위치 비교 (같은 시작이면 긴 단어가 이긴다).
		// 괄호 안 수식("(최소주문단위 10개)"의 '소주')이 위치를 오염시키므로 괄호 그룹은 제거 후 비교
		String flat = stripParenGroups(name);
		int lastExcluded = Math.max(lastEndOfAny(flat, BEVERAGE_TYPE), lastEndOfAny(flat, NON_DESSERT_TYPE));
		int lastDessert = lastEndOfAny(flat, DESSERT_TYPE);
		if (lastDessert > lastExcluded && lastDessert > 0
			&& DESSERT_FLAVOR_SUFFIX.matcher(flat.substring(lastDessert).strip()).matches()) {
			return hasParentheticalBeverageSuffix(name);
		}
		if (lastExcluded >= 0 && lastExcluded >= lastDessert) {
			return true;
		}

		// 3. 끝단어 전용 토큰 — 수량·단위 괄호를 층별로 벗기며 이름 끝을 검사
		String remaining = name.strip();
		while (!remaining.isEmpty()) {
			String tail = trimTrailingNoise(remaining);
			if (endsWithAny(tail, DESSERT_TYPE)) {
				return false; // 디저트어로 끝나면 통과 우선 (비스코티·우유식빵)
			}
			if (endsWithAny(tail, BEVERAGE_SUFFIX_ONLY) || endsWithAny(tail, NON_DESSERT_SUFFIX_ONLY)) {
				return true;
			}
			if (tail.endsWith(")")) {
				int open = tail.lastIndexOf('(');
				if (open < 0) {
					break;
				}
				String inner = tail.substring(open + 1, tail.length() - 1).strip();
				// "(슬림캔)" — 괄호 안 단위가 음료 신호일 수 있다
				if (!endsWithAny(inner, DESSERT_TYPE) && endsWithAny(inner, BEVERAGE_SUFFIX_ONLY)) {
					return true;
				}
				remaining = tail.substring(0, open);
				continue;
			}
			break;
		}
		return false;
	}

	/** Preserve drink/container evidence that stripping flavor annotations would otherwise hide. */
	private boolean hasParentheticalBeverageSuffix(String name) {
		var groups = PAREN_CONTENT.matcher(name);
		while (groups.find()) {
			String inner = trimTrailingNoise(groups.group(1).strip());
			if (!endsWithAny(inner, DESSERT_TYPE) && endsWithAny(inner, BEVERAGE_SUFFIX_ONLY)) return true;
		}
		return false;
	}

	/** 후보 단어들 중 문자열에서 가장 뒤에 "끝나는" 위치 (index + length, 없으면 -1) */
	private int lastEndOfAny(String text, List<String> words) {
		int last = -1;
		for (String word : words) {
			int index = text.lastIndexOf(word);
			if (index >= 0 && index + word.length() > last) {
				last = index + word.length();
			}
		}
		return last;
	}

	private boolean endsWithAny(String text, List<String> words) {
		for (String word : words) {
			if (text.endsWith(word)) {
				return true;
			}
		}
		return false;
	}

	private String trimTrailingNoise(String text) {
		int end = text.length();
		while (end > 0 && TRAILING_NOISE.indexOf(text.charAt(end - 1)) >= 0) {
			end--;
		}
		return text.substring(0, end);
	}

	/** 괄호 그룹을 안쪽부터 반복 제거 — 중첩("(M (ICE))")도 처리. 짝 안 맞는 괄호는 남는다 */
	private String stripParenGroups(String text) {
		String current = text;
		while (current.indexOf('(') >= 0) {
			String next = current.replaceAll("\\([^()]*\\)", " ");
			if (next.equals(current)) {
				break;
			}
			current = next;
		}
		return current;
	}
}
