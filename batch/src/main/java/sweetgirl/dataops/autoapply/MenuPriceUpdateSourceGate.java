package sweetgirl.dataops.autoapply;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.sql.DataSource;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import sweetgirl.dataops.reconcile.enums.ProvenanceSource;
import sweetgirl.dataops.reconcile.service.ReconcileService;
import sweetgirl.dataops.serving.client.ServingReader;
import sweetgirl.dataops.serving.client.ServingReader.MenuUpdateState;
import sweetgirl.dataops.serving.dto.MenuPriceRevision;

@Service
@ConditionalOnProperty(name = "dataops.auto-apply.enabled", havingValue = "true")
public class MenuPriceUpdateSourceGate {
	private static final Pattern TARGET = Pattern.compile("menu\\.(\\d+)\\.(price|description)");
	private final JdbcTemplate jdbc;
	private final ObjectProvider<ServingReader> readers;
	private final MenuUpdateEvidencePolicy evidencePolicy;

	public MenuPriceUpdateSourceGate(DataSource dataSource, ObjectProvider<ServingReader> readers,
			MenuUpdateEvidencePolicy evidencePolicy) {
		this.jdbc = new JdbcTemplate(dataSource);
		this.readers = readers;
		this.evidencePolicy = evidencePolicy;
	}

	public record Verification(boolean registeredPriceBaseline, MenuPriceRevision revision) {
		static Verification ordinary() { return new Verification(false, null); }
	}

	private record Registration(String externalId, String sourceMenuId, String menuName, int baselinePrice,
			LocalDateTime baselineUpdatedAt) {}

	public Verification verify(AutomaticApplyQueryService.CaptureResponseDto capture, AutomaticCandidate candidate,
			Map<String, ProvenanceSource> sources) {
		Matcher target = TARGET.matcher(candidate.target());
		if (!target.matches()) return Verification.ordinary();
		long menuId = Long.parseLong(target.group(1));
		Optional<Registration> registration = target.group(2).equals("price")
			? findRegistration(capture.request().storeId(), menuId) : Optional.empty();
		if (candidate.source() != ProvenanceSource.BAEMIN) {
			if (registration.isPresent()) throw hold(AutomaticApplyException.Reason.SOURCE_CONFLICT);
			return Verification.ordinary();
		}
		ServingReader reader = readers.getIfAvailable();
		if (reader == null) throw hold(AutomaticApplyException.Reason.SOURCE_UNKNOWN);
		List<MenuUpdateState> menus = reader.findMenuUpdateStates(capture.request().storeId());
		MenuUpdateState current = menus.stream().filter(menu -> menu.menuId() == menuId).findFirst()
			.orElseThrow(() -> hold(AutomaticApplyException.Reason.CANDIDATE_CONFLICT));
		if (current.userAdded()) throw hold(AutomaticApplyException.Reason.PROTECTED_SOURCE);
		if (menus.stream().filter(menu -> ReconcileService.menuKey(menu.name()).equals(ReconcileService.menuKey(current.name()))).count() != 1)
			throw hold(AutomaticApplyException.Reason.MENU_SOURCE_ID_CONFLICT);
		if (registration.isPresent() && (!registration.get().externalId().equals(capture.request().externalId())
			|| !registration.get().menuName().equals(current.name())))
			throw hold(AutomaticApplyException.Reason.MENU_SOURCE_ID_CONFLICT);
		evidencePolicy.verify(candidate, capture.request().payload(), capture.request().externalId(), current.name(),
			registration.map(Registration::sourceMenuId).orElse(null));
		if (!target.group(2).equals("price")) return Verification.ordinary();
		boolean unattributed = !sources.containsKey(candidate.target()) && !sources.containsKey("menu." + menuId);
		boolean bootstrap = unattributed && registration.filter(binding -> Objects.equals(current.price(), binding.baselinePrice())
			&& Objects.equals(current.updatedAt(), binding.baselineUpdatedAt())).isPresent();
		// 출처가 없는 첫 반영은 등록 당시 가격뿐 아니라 행 수정 시각까지 일치해야 한다.
		if (unattributed && registration.isPresent() && !bootstrap)
			throw hold(AutomaticApplyException.Reason.CANDIDATE_CONFLICT);
		return new Verification(bootstrap, new MenuPriceRevision(menuId, current.name(), current.updatedAt()));
	}

	private Optional<Registration> findRegistration(long storeId, long menuId) {
		return jdbc.query("SELECT external_id,source_menu_id,menu_name,baseline_price,baseline_updated_at "
			+ "FROM menu_price_update_source WHERE store_id=? AND menu_id=? AND source='BAEMIN'",
			(row, index) -> new Registration(row.getString(1), row.getString(2), row.getString(3), row.getInt(4),
				row.getObject(5, LocalDateTime.class)), storeId, menuId).stream().findFirst();
	}

	private static AutomaticApplyException.Hold hold(AutomaticApplyException.Reason reason) {
		return new AutomaticApplyException.Hold(reason);
	}
}
