"""검토한 과거 관측으로 이후 가격 갱신 출처를 등록한다. 최초 출처 복원이나 운영 쓰기를 하지 않는다.

기본은 dry-run이며 --execute와 검토 파일의 --sha256을 명시해야 DataOps 정책을 저장한다.
--schedule-refresh를 명시한 경우에만 다음 정기 수집을 앞당긴다.
"""
import argparse
from datetime import datetime, timezone
import hashlib
import json
from pathlib import Path
import re
import unicodedata

from psycopg2.extras import Json, RealDictCursor
from psycopg2.extensions import TRANSACTION_STATUS_IDLE

import local_db
from cloud_runtime import serving_connect
from menu_composition import TERMS, DRINKS, DESSERTS, mixed_set


POLICY = 'BAEMIN_PRICE_UPDATE_SOURCE'
MAX_PRICE = 2_147_483_647
DESSERT_WORDS = DESSERTS
BEVERAGE_WORDS = re.compile('|'.join(map(re.escape, DRINKS)), re.I)
MIXED_MENU = re.compile(TERMS['registrationMixedName'], re.I)
BEVERAGE_GROUP = re.compile(TERMS['beverageGroup'], re.I)


def require(condition, message):
    if not condition:
        raise ValueError(message)


def positive(value):
    return type(value) is int and 0 < value < 2 ** 63


def instant(value):
    require(isinstance(value, str), 'observation time must be text')
    parsed = datetime.fromisoformat(value.replace('Z', '+00:00'))
    require(parsed.tzinfo is not None and parsed.utcoffset() is not None, 'observation time requires timezone')
    require(datetime(1970, 1, 1, tzinfo=timezone.utc) <= parsed <= datetime.now(timezone.utc), 'observation time outside valid range')
    return parsed


def revision(value):
    require(isinstance(value, str), 'serving revision must be text')
    parsed = datetime.fromisoformat(value)
    require(parsed.tzinfo is None, 'serving revision must match timestamp without timezone')
    return parsed


def price(value):
    require(type(value) is str and re.fullmatch(r'[0-9]{1,10}', value) is not None,
            'source price must be a decimal integer string')
    number = int(value)
    require(number <= MAX_PRICE, 'source price overflows serving integer')
    return number


def name_key(value):
    require(isinstance(value, str) and 0 < len(value) <= 255 and value.strip(), 'invalid menu name')
    return re.sub(r'[\W_]+', '', unicodedata.normalize('NFKC', value)).casefold()


def resolve(payload, value):
    visited = set()
    while isinstance(value, dict) and '__ref' in value:
        reference = value['__ref']
        require(isinstance(reference, str) and reference in payload and reference not in visited
                and len(visited) < 8, 'unresolved or cyclic reference')
        visited.add(reference)
        value = payload[reference]
    return value


def source_menus(raw, external_id):
    require(isinstance(raw, dict) and not raw.get('errors'), 'raw response is missing or partial')
    query = raw.get('ROOT_QUERY')
    require(isinstance(query, dict), 'raw root missing')
    roots = [(key, value) for key, value in query.items() if key.startswith('placeDetail(') and key.endswith(')')]
    require(len(roots) == 1, 'place detail must be unique')
    arguments = json.loads(roots[0][0][12:-1])
    require(str(arguments.get('input', arguments).get('id')) == external_id, 'root external identity mismatch')
    root = resolve(raw, roots[0][1])
    require(isinstance(root, dict), 'place root is not an object')
    base = resolve(raw, root.get('base'))
    require(isinstance(base, dict) and str(base.get('id')) == external_id, 'base external identity mismatch')
    baemin = resolve(raw, root.get('baemin'))
    require(isinstance(baemin, dict), 'BAEMIN source not provided')
    items, groups = resolve(raw, baemin.get('menus')), resolve(raw, baemin.get('menuGroups'))
    require(isinstance(items, list) and items and isinstance(groups, list), 'BAEMIN list/group structure changed')
    menus = [resolve(raw, value) for value in items]
    members = []
    group_names = {}
    for group_reference in groups:
        group = resolve(raw, group_reference)
        require(isinstance(group, dict) and group.get('__typename') == 'PlaceDetail_BaeminMenuGroup'
                and isinstance(group.get('name'), str), 'BAEMIN group structure changed')
        grouped = resolve(raw, group.get('menus'))
        require(isinstance(grouped, list), 'BAEMIN group members missing')
        for reference in grouped:
            member = resolve(raw, reference)
            members.append(member)
            if isinstance(member, dict):
                group_names.setdefault(member.get('menuId'), []).append(group['name'])
    for menu in menus + members:
        require(isinstance(menu, dict) and menu.get('__typename') == 'PlaceDetail_BaeminMenu'
                and menu.get('source') == 'baemin', 'menu has unverified source')
        require(isinstance(menu.get('id'), str) and menu['id']
                and isinstance(menu.get('menuId'), str) and menu['menuId'], 'source menu identity missing')
        name_key(menu.get('name'))
    require(len({menu['id'] for menu in menus}) == len(menus), 'duplicate root source menu identity')
    return menus, members, group_names


def verify_entry(raw, external_id, entry, *, historical):
    menus, members, groups = source_menus(raw, external_id)
    candidates = [menu for menu in menus if menu['menuId'] == entry['sourceMenuId']]
    require(len(candidates) == 1, 'registered source menu is not a unique root member')
    selected = candidates[0]
    require(selected['name'] == entry['name'], 'source menu name changed')
    observed_price = price(selected.get('price'))
    require(selected.get('desc') is None or isinstance(selected['desc'], str), 'selected description shape changed')
    key = name_key(entry['name'])
    for menu in menus + members:
        if menu['id'] == selected['id'] or menu['menuId'] == selected['menuId']:
            require(menu['id'] == selected['id'] and menu['menuId'] == selected['menuId']
                    and menu['name'] == selected['name'] and price(menu.get('price')) == observed_price
                    and menu.get('desc') == selected.get('desc'), 'selected group member conflicts with root fields')
        if name_key(menu['name']) == key:
            require(menu['id'] == selected['id'] and menu['menuId'] == selected['menuId'],
                    'same name belongs to another source menu identity')
    require(not mixed_set(entry['name'], selected.get('desc'), groups.get(entry['sourceMenuId'], [])),
            'MIXED_MENU_SET_REVIEW_REQUIRED: mixed set cannot adopt price source')
    require(not MIXED_MENU.search(entry['name']) and not BEVERAGE_WORDS.search(entry['name'])
            and any(word in entry['name'] for word in DESSERT_WORDS), 'drink, mixed set, or unclassified menu cannot adopt price source')
    require(not any(BEVERAGE_GROUP.search(group) for group in groups.get(entry['sourceMenuId'], [])),
            'drink group cannot adopt price source')
    if historical:
        require(observed_price == entry['baselinePrice'], 'historical price does not match baseline')
    return observed_price


def validate_bundle(bundle):
    require(isinstance(bundle, dict) and type(bundle.get('version')) is int and bundle['version'] == 1
            and bundle.get('policy') == POLICY, 'unsupported policy bundle')
    require(positive(bundle.get('storeId')), 'invalid store identity')
    require(isinstance(bundle.get('externalId'), str) and re.fullmatch(r'[0-9]+', bundle['externalId']), 'invalid external identity')
    entries = bundle.get('entries')
    require(isinstance(entries, list) and 1 <= len(entries) <= 50, 'select 1-50 price fields')
    menu_ids, source_ids, names = set(), set(), set()
    for entry in entries:
        require(isinstance(entry, dict) and positive(entry.get('menuId')) and entry['menuId'] not in menu_ids, 'invalid or repeated menu ID')
        require(type(entry.get('baselinePrice')) is int and 0 <= entry['baselinePrice'] <= MAX_PRICE, 'invalid baseline price')
        require(isinstance(entry.get('sourceMenuId'), str)
                and re.fullmatch(r'[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}', entry['sourceMenuId']), 'invalid source menu ID')
        key = name_key(entry.get('name'))
        require(entry['sourceMenuId'] not in source_ids and key not in names, 'duplicate source identity or menu name')
        revision(entry.get('servingUpdatedAt'))
        menu_ids.add(entry['menuId']); source_ids.add(entry['sourceMenuId']); names.add(key)
    snapshots = bundle.get('historicalSnapshots')
    require(isinstance(snapshots, list) and 2 <= len(snapshots) <= 20, 'at least two historical observations required')
    snapshot_ids, observed_times = set(), set()
    for snapshot in snapshots:
        require(isinstance(snapshot, dict) and snapshot.get('namespace') == 'legacy-local-dataops'
                and positive(snapshot.get('id')) and snapshot['id'] not in snapshot_ids, 'historical snapshot namespace or ID invalid')
        observed = instant(snapshot.get('observedAt'))
        require(observed not in observed_times, 'historical observation times must be distinct')
        if 'storeId' in snapshot:
            require(snapshot['storeId'] == bundle['storeId'], 'historical store mismatch')
        snapshot_ids.add(snapshot['id']); observed_times.add(observed)
        for entry in entries:
            verify_entry(snapshot.get('raw'), bundle['externalId'], entry, historical=True)
    latest = bundle.get('latestSnapshot')
    require(isinstance(latest, dict) and latest.get('namespace') == 'cloud-response-capture'
            and isinstance(latest.get('id'), str) and 1 <= len(latest['id']) <= 64, 'latest cloud capture reference required')
    require(isinstance(latest.get('payloadDigest'), str) and re.fullmatch(r'[a-f0-9]{64}', latest['payloadDigest']), 'latest capture digest required')
    require(instant(latest.get('observedAt')) > max(observed_times), 'latest capture must follow historical observations')
    require('raw' not in latest, 'latest raw must be loaded from the registered cloud capture')
    return entries


def load_bundle(path, expected_sha):
    require(isinstance(expected_sha, str) and re.fullmatch(r'[a-f0-9]{64}', expected_sha), 'reviewed file SHA256 is required')
    content = Path(path).read_bytes()
    require(len(content) <= 10 * 1024 * 1024, 'evidence file exceeds 10 MiB')
    require(hashlib.sha256(content).hexdigest() == expected_sha, 'evidence file hash mismatch')
    bundle = json.loads(content)
    validate_bundle(bundle)
    return bundle


def verify_latest(cursor, bundle, entries):
    expected = bundle['latestSnapshot']
    cursor.execute('SELECT capture_id,store_id,source,external_id,observed_at,payload,payload_digest,status,target_verified,processed_response '
                   'FROM response_capture WHERE capture_id=%s', (expected['id'],))
    capture = cursor.fetchone()
    require(capture is not None and capture['store_id'] == bundle['storeId'] and capture['source'] == 'NAVER'
            and capture['external_id'] == bundle['externalId'], 'latest capture identity changed')
    require(capture['observed_at'] == instant(expected['observedAt']) and capture['payload_digest'] == expected['payloadDigest'],
            'latest capture time or digest mismatch')
    require(hashlib.sha256(capture['payload'].encode('utf-8')).hexdigest() == capture['payload_digest'], 'stored raw digest mismatch')
    receipt = json.loads(capture['processed_response'] or 'null')
    require(capture['target_verified'] and capture['status'] in ('READY', 'PARTIAL') and isinstance(receipt, dict)
            and receipt.get('assessment') in ('READY', 'PARTIAL')
            and receipt.get('menuSources', {}).get('baemin') == 'AVAILABLE', 'latest capture is not a verified BAEMIN observation')
    cursor.execute('SELECT EXISTS(SELECT 1 FROM response_capture newer JOIN response_capture current ON current.capture_id=%s '
                   'WHERE newer.store_id=current.store_id AND newer.source=current.source AND newer.capture_id<>current.capture_id '
                   'AND (newer.received_at>=current.received_at OR newer.observed_at>current.observed_at)) AS stale', (expected['id'],))
    require(not cursor.fetchone()['stale'], 'reviewed capture is no longer latest; review fresh evidence')
    raw = json.loads(capture['payload'])
    return {entry['menuId']: verify_entry(raw, bundle['externalId'], entry, historical=False) for entry in entries}


def register(dataops, serving, bundle, digest, *, execute=False, schedule_refresh=False):
    entries = validate_bundle(bundle)
    require(isinstance(digest, str) and re.fullmatch(r'[a-f0-9]{64}', digest), 'reviewed file SHA256 is required')
    require(not dataops.autocommit and not serving.autocommit, 'dedicated transactional connections required')
    require(dataops.get_transaction_status() == TRANSACTION_STATUS_IDLE
            and serving.get_transaction_status() == TRANSACTION_STATUS_IDLE, 'dedicated idle connections required')
    store_id = bundle['storeId']
    registered = already = 0
    try:
        with dataops.cursor(cursor_factory=RealDictCursor) as cursor, serving.cursor(cursor_factory=RealDictCursor) as reader:
            for connection in (cursor, reader):
                connection.execute("SET LOCAL lock_timeout='3s'")
                connection.execute("SET LOCAL statement_timeout='10s'")
            reader.execute('SET TRANSACTION READ ONLY')
            cursor.execute('SELECT pg_try_advisory_xact_lock(%s) AS locked', (-(1 << 63) | store_id,))
            require(cursor.fetchone()['locked'], 'store observation or approval is busy')
            cursor.execute("SELECT id,external_id,state,refresh_run_id, "
                           "(last_attempt_at IS NULL OR last_attempt_at < timezone('Asia/Seoul', current_timestamp)-interval '2 hours') AS lease_free "
                           "FROM store_sync_state WHERE store_id=%s AND source='NAVER' FOR UPDATE NOWAIT", (store_id,))
            state = cursor.fetchone()
            require(state is not None and state['external_id'] == bundle['externalId'] and state['state'] == 'ACTIVE', 'store sync identity or state changed')
            require(state['lease_free'] and state['refresh_run_id'] is None, 'store has an active lease or refresh reservation')
            cursor.execute("SELECT EXISTS(SELECT 1 FROM refresh_run_item WHERE sync_state_id=%s AND outcome='PENDING') AS pending", (state['id'],))
            require(not cursor.fetchone()['pending'], 'store has pending refresh work')
            cursor.execute("SELECT EXISTS(SELECT 1 FROM change_proposal WHERE store_id=%s AND status IN ('APPLYING','UNKNOWN')) AS pending", (store_id,))
            require(not cursor.fetchone()['pending'], 'store has an applying or unknown proposal')
            latest_prices = verify_latest(cursor, bundle, entries)
            cursor.execute('INSERT INTO menu_price_source_evidence(bundle_sha256,bundle) VALUES(%s,%s) '
                           'ON CONFLICT(bundle_sha256) DO NOTHING', (digest, Json(bundle)))
            cursor.execute('SELECT bundle=%s AS matches FROM menu_price_source_evidence WHERE bundle_sha256=%s',
                           (Json(bundle), digest))
            require(cursor.fetchone()['matches'], 'existing evidence bundle differs from reviewed evidence')
            for entry in sorted(entries, key=lambda value: value['menuId']):
                menu_id = entry['menuId']
                cursor.execute('SELECT field,source FROM store_field_provenance WHERE store_id=%s AND field=ANY(%s) FOR UPDATE NOWAIT',
                               (store_id, [f'menu.{menu_id}', f'menu.{menu_id}.price']))
                require(not cursor.fetchall(), 'existing whole-menu or price provenance must not be overwritten')
                reader.execute('SELECT m.store_id,m.name,m.price,m.updated_at,m.created_by_member_id,m.deleted_at,s.naver_place_id,s.status '
                               'FROM public.menu m JOIN public.store s ON s.id=m.store_id WHERE m.id=%s', (menu_id,))
                current = reader.fetchone()
                require(current is not None and current['store_id'] == store_id and current['naver_place_id'] == bundle['externalId']
                        and current['status'] == 'ACTIVE', 'serving menu/store identity changed')
                require(current['created_by_member_id'] is None and current['deleted_at'] is None, 'user or deleted menu is protected')
                require(current['name'] == entry['name'] and current['price'] == entry['baselinePrice']
                        and current['updated_at'] == revision(entry['servingUpdatedAt']), 'serving baseline or reviewed revision changed')
                reader.execute('SELECT id,name FROM public.menu WHERE store_id=%s AND deleted_at IS NULL AND id<>%s', (store_id, menu_id))
                require(not any(name_key(other['name']) == name_key(entry['name']) for other in reader.fetchall()),
                        'serving menu name is ambiguous')
                evidence = {'policy': POLICY, 'entry': entry, 'latestPrice': latest_prices[menu_id],
                            'latestSnapshot': bundle['latestSnapshot']}
                cursor.execute('SELECT * FROM menu_price_update_source WHERE store_id=%s AND menu_id=%s FOR UPDATE NOWAIT', (store_id, menu_id))
                existing = cursor.fetchone()
                if existing:
                    require(existing['bundle_sha256'] == digest and existing['external_id'] == bundle['externalId']
                            and existing['source'] == 'BAEMIN' and existing['source_menu_id'] == entry['sourceMenuId']
                            and existing['menu_name'] == entry['name'] and existing['baseline_price'] == entry['baselinePrice']
                            and existing['baseline_updated_at'] == revision(entry['servingUpdatedAt'])
                            and existing['evidence'] == evidence, 'existing registration or audit differs from reviewed evidence')
                    already += 1
                    continue
                cursor.execute('INSERT INTO menu_price_update_source(store_id,menu_id,external_id,source_menu_id,menu_name,baseline_price,baseline_updated_at,bundle_sha256,evidence) '
                               'VALUES(%s,%s,%s,%s,%s,%s,%s,%s,%s)',
                               (store_id, menu_id, bundle['externalId'], entry['sourceMenuId'], entry['name'], entry['baselinePrice'],
                                revision(entry['servingUpdatedAt']), digest, Json(evidence)))
                registered += 1
            if schedule_refresh:
                cursor.execute("UPDATE store_sync_state SET next_due_at=timezone('Asia/Seoul', current_timestamp) WHERE id=%s", (state['id'],))
        if execute:
            dataops.commit()
        else:
            dataops.rollback()
        return {'mode': 'execute' if execute else 'dry-run', 'policy': POLICY, 'registered': registered,
                'already_registered': already, 'schedule_refresh': schedule_refresh, 'store_id': store_id,
                'latest_prices': latest_prices, 'serving_updated': 0, 'provenance_restored': 0}
    except BaseException:
        dataops.rollback()
        raise
    finally:
        serving.rollback()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--bundle', type=Path, required=True)
    parser.add_argument('--sha256', required=True)
    parser.add_argument('--execute', action='store_true')
    parser.add_argument('--schedule-refresh', action='store_true')
    args = parser.parse_args()
    bundle = load_bundle(args.bundle, args.sha256)
    dataops, serving = local_db.connect(), None
    try:
        serving = serving_connect()
        print(json.dumps(register(dataops, serving, bundle, args.sha256, execute=args.execute,
                                  schedule_refresh=args.schedule_refresh), ensure_ascii=False))
    finally:
        dataops.close()
        if serving is not None:
            serving.close()


if __name__ == '__main__':
    main()
