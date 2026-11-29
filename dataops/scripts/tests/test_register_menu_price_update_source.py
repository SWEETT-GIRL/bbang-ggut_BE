"""가격 갱신 정책의 근거 검증과 로컬 PostgreSQL 원자성 검증."""
import copy
import hashlib
import json
import os
from pathlib import Path
import sys
import tempfile
import unittest
import uuid

import psycopg2
from psycopg2 import sql
from psycopg2.extensions import parse_dsn

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import register_menu_price_update_source as adoption


def raw(prices=(3300, 3300)):
    menus = [{'__typename': 'PlaceDetail_BaeminMenu', 'id': str(index), 'menuId': f'13911932_{index}',
              'name': name, 'source': 'baemin', 'price': str(prices[index - 1])}
             for index, name in enumerate(('초코마카롱', '블루베리마카롱'), 1)]
    return {'ROOT_QUERY': {'placeDetail({"input":{"id":"123"}})': {
        'base': {'__ref': 'base'}, 'baemin': {'menus': [{'__ref': 'menu1'}, {'__ref': 'menu2'}],
        'menuGroups': [{'__typename': 'PlaceDetail_BaeminMenuGroup', 'name': '마카롱',
                        'menus': [{'__ref': 'menu1'}, {'__ref': 'menu2'}]}]}}},
        'base': {'id': '123'}, 'menu1': menus[0], 'menu2': menus[1]}


def payload_text(value):
    return json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(',', ':'))


def bundle():
    latest_raw = payload_text(raw((3500, 3500)))
    return {'version': 1, 'policy': adoption.POLICY, 'storeId': 1, 'externalId': '123',
            'historicalSnapshots': [
                {'namespace': 'legacy-local-dataops', 'id': 10, 'observedAt': '2026-09-01T10:00:00+09:00', 'raw': raw()},
                {'namespace': 'legacy-local-dataops', 'id': 11, 'observedAt': '2026-10-01T10:00:00+09:00', 'raw': raw()}],
            'latestSnapshot': {'namespace': 'cloud-response-capture', 'id': 'capture-1',
                               'payloadDigest': hashlib.sha256(latest_raw.encode()).hexdigest(),
                               'observedAt': '2026-11-29T11:41:50+00:00'},
            'entries': [{'menuId': index + 6, 'name': name, 'baselinePrice': 3300,
                         'servingUpdatedAt': '2026-07-21 13:06:33.838718', 'sourceMenuId': f'13911932_{index}'}
                        for index, name in enumerate(('초코마카롱', '블루베리마카롱'), 1)]}


def baemin(value):
    return next(iter(value['ROOT_QUERY'].values()))['baemin']


class PriceSourceEvidenceTest(unittest.TestCase):
    def test_historical_root_membership_and_reviewed_file_hash(self):
        self.assertEqual(len(adoption.validate_bundle(bundle())), 2)
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / 'reviewed.json'
            path.write_text(json.dumps(bundle(), ensure_ascii=False))
            digest = hashlib.sha256(path.read_bytes()).hexdigest()
            self.assertEqual(adoption.load_bundle(path, digest), bundle())
            path.write_text(path.read_text() + '\n')
            with self.assertRaisesRegex(ValueError, 'hash mismatch'):
                adoption.load_bundle(path, digest)

    def test_missing_changed_or_repeated_historical_identity_is_rejected(self):
        mutations = (
            lambda value: value.update(historicalSnapshots=value['historicalSnapshots'][:1]),
            lambda value: value['historicalSnapshots'][1].update(id=10),
            lambda value: value['historicalSnapshots'][1].update(observedAt='2026-09-01T10:00:00+09:00'),
            lambda value: value['historicalSnapshots'][0]['raw']['base'].update(id='999'),
            lambda value: value['historicalSnapshots'][0]['raw']['menu1'].update(menuId='other'),
            lambda value: value['historicalSnapshots'][0]['raw']['menu1'].update(name='다른마카롱'),
            lambda value: value['historicalSnapshots'][0]['raw']['menu1'].update(price='3500'),
            lambda value: value['historicalSnapshots'][0]['raw']['menu1'].update(source='naver'),
            lambda value: value['historicalSnapshots'][0]['raw'].pop('menu1'),
            lambda value: value['entries'][0].update(menuId=True),
            lambda value: value['entries'][0].update(baselinePrice=True),
            lambda value: value['entries'].append(copy.deepcopy(value['entries'][0])),
        )
        for mutate in mutations:
            value = bundle(); mutate(value)
            with self.subTest(mutation=mutate), self.assertRaises((ValueError, TypeError)):
                adoption.validate_bundle(value)

    def test_null_boolean_fractional_negative_or_overflow_source_prices_are_rejected(self):
        for invalid in (None, True, False, 3300, -1, '-1', '3300.0', '2147483648', ''):
            value = bundle()
            value['historicalSnapshots'][0]['raw']['menu1']['price'] = invalid
            with self.subTest(price=invalid), self.assertRaises(ValueError):
                adoption.validate_bundle(value)

    def test_group_only_same_name_with_another_identity_is_rejected(self):
        value = bundle()
        first = value['historicalSnapshots'][0]['raw']
        first['stale'] = {**first['menu1'], 'id': 'stale', 'menuId': 'another-id'}
        baemin(first)['menuGroups'][0]['menus'].append({'__ref': 'stale'})
        with self.assertRaisesRegex(ValueError, 'same name'):
            adoption.validate_bundle(value)

    def test_selected_group_payload_cannot_disagree_with_root_price_or_description(self):
        for changed in ({'price': '3500'}, {'price': True}, {'desc': '다른 설명'}):
            value = bundle()
            first = value['historicalSnapshots'][0]['raw']
            baemin(first)['menuGroups'][0]['menus'][0] = {**first['menu1'], **changed}
            with self.subTest(changed=changed), self.assertRaises(ValueError):
                adoption.validate_bundle(value)

    def test_group_only_target_and_duplicate_root_ids_are_rejected(self):
        value = bundle()
        baemin(value['historicalSnapshots'][0]['raw'])['menus'] = [{'__ref': 'menu2'}]
        with self.assertRaisesRegex(ValueError, 'unique root'):
            adoption.validate_bundle(value)
        value = bundle()
        baemin(value['historicalSnapshots'][0]['raw'])['menus'].append({'__ref': 'menu1'})
        with self.assertRaisesRegex(ValueError, 'duplicate root'):
            adoption.validate_bundle(value)

    def test_unselected_products_do_not_expand_the_selected_identity_scope(self):
        value = bundle()
        for snapshot in value['historicalSnapshots']:
            payload = snapshot['raw']
            payload['drink1'] = {**payload['menu1'], 'id': 'drink1', 'menuId': 'same-unselected-product', 'name': '음료 A'}
            payload['drink2'] = {**payload['drink1'], 'id': 'drink2', 'name': '음료 B'}
            baemin(payload)['menus'].extend([{'__ref': 'drink1'}, {'__ref': 'drink2'}])
        self.assertEqual(len(adoption.validate_bundle(value)), 2)
        first = value['historicalSnapshots'][0]['raw']
        first['selected-duplicate'] = {**first['menu1'], 'id': 'selected-duplicate'}
        baemin(first)['menus'].append({'__ref': 'selected-duplicate'})
        with self.assertRaisesRegex(ValueError, 'unique root'):
            adoption.validate_bundle(value)

    def test_drinks_mixed_sets_and_drink_groups_cannot_register(self):
        for name in ('딸기라떼', '마카롱+아메리카노', '마카롱 세트', '시그니처'):
            value = bundle()
            value['entries'][0]['name'] = name
            for snapshot in value['historicalSnapshots']:
                snapshot['raw']['menu1']['name'] = name
            with self.subTest(name=name), self.assertRaisesRegex(ValueError, 'cannot adopt'):
                adoption.validate_bundle(value)
        value = bundle()
        baemin(value['historicalSnapshots'][0]['raw'])['menuGroups'][0]['name'] = 'COFFEE'
        with self.assertRaisesRegex(ValueError, 'drink group'):
            adoption.validate_bundle(value)

    def test_shared_composition_cases_distinguish_ingredients_from_products(self):
        path = Path(__file__).resolve().parents[3] / 'batch/src/test/resources/dataops/menu-composition-cases.json'
        for example in json.loads(path.read_text()):
            with self.subTest(name=example['name'], description=example['description']):
                self.assertEqual(adoption.mixed_set(example['name'], example['description'], []), example['mixed'])


    def test_latest_raw_cannot_be_relabelled_or_replaced_in_the_bundle(self):
        value = bundle(); value['latestSnapshot']['raw'] = raw()
        with self.assertRaisesRegex(ValueError, 'loaded from'):
            adoption.validate_bundle(value)
        value = bundle(); value['latestSnapshot']['namespace'] = 'legacy-local-dataops'
        with self.assertRaisesRegex(ValueError, 'cloud capture'):
            adoption.validate_bundle(value)

    def test_description_only_mixed_sets_are_rejected_but_pairing_and_dessert_sets_are_not(self):
        for description in ('마카롱 2개 + 아메리카노', '아메리카노 1잔, 도넛 1개', '도넛 1개/쥬스 1잔', '마카롱 & 쉐이크', '도넛 콤보 아이스티'):
            value = bundle()
            value['historicalSnapshots'][0]['raw']['menu1']['desc'] = description
            with self.subTest(description=description), self.assertRaisesRegex(ValueError, 'MIXED_MENU_SET_REVIEW_REQUIRED'):
                adoption.validate_bundle(value)
        for description in ('마카롱, 커피 쿠키', '마카롱 + 아메리카노 추천', '라떼와 어울리는 마카롱', '마카롱 + 쿠키'):
            value = bundle()
            value['historicalSnapshots'][0]['raw']['menu1']['desc'] = description
            self.assertEqual(len(adoption.validate_bundle(value)), 2)


@unittest.skipUnless(os.environ.get('DATAOPS_PRICE_SOURCE_TEST_DSN'), 'dedicated localhost PostgreSQL required')
class PriceSourcePostgresTest(unittest.TestCase):
    def setUp(self):
        self.dsn = os.environ['DATAOPS_PRICE_SOURCE_TEST_DSN']
        configuration = parse_dsn(self.dsn)
        self.assertIn(configuration.get('host'), ('127.0.0.1', 'localhost'))
        self.assertEqual(configuration.get('port'), '25476', 'use the dedicated review fixture only')
        self.admin = psycopg2.connect(self.dsn); self.admin.autocommit = True
        self.database = 'price_source_test_' + uuid.uuid4().hex
        with self.admin.cursor() as cursor:
            cursor.execute(sql.SQL('CREATE DATABASE {}').format(sql.Identifier(self.database)))
        self.db = psycopg2.connect(self.dsn, dbname=self.database)
        self.reader = psycopg2.connect(self.dsn, dbname=self.database)
        self.reviewed = bundle()
        with self.db.cursor() as cursor:
            cursor.execute('CREATE TABLE store_sync_state(id bigint,store_id bigint,source text,external_id text,state text,last_attempt_at timestamp,next_due_at timestamp,refresh_run_id uuid)')
            cursor.execute("INSERT INTO store_sync_state VALUES(1,1,'NAVER','123','ACTIVE',NULL,'2030-01-01',NULL)")
            cursor.execute('CREATE TABLE refresh_run_item(sync_state_id bigint,outcome text)')
            cursor.execute('CREATE TABLE change_proposal(store_id bigint,target text,status text)')
            cursor.execute('CREATE TABLE store_field_provenance(store_id bigint,field text,source text,snapshot_id bigint,PRIMARY KEY(store_id,field))')
            cursor.execute('CREATE TABLE response_capture(capture_id text,store_id bigint,source text,external_id text,observed_at timestamptz,received_at timestamptz,payload text,payload_digest text,status text,target_verified bool,processed_response text)')
            cursor.execute("INSERT INTO response_capture VALUES(%s,1,'NAVER','123',%s,%s,%s,%s,'PARTIAL',true,%s)",
                           ('capture-1', self.reviewed['latestSnapshot']['observedAt'], self.reviewed['latestSnapshot']['observedAt'],
                            payload_text(raw((3500, 3500))), self.reviewed['latestSnapshot']['payloadDigest'],
                            json.dumps({'assessment': 'PARTIAL', 'menuSources': {'baemin': 'AVAILABLE'}})))
            cursor.execute('CREATE TABLE store(id bigint,naver_place_id text,status text)')
            cursor.execute("INSERT INTO store VALUES(1,'123','ACTIVE')")
            cursor.execute('CREATE TABLE menu(id bigint,store_id bigint,name text,price int,created_at timestamp,updated_at timestamp,created_by_member_id bigint,deleted_at timestamp)')
            for entry in self.reviewed['entries']:
                cursor.execute('INSERT INTO menu VALUES(%s,1,%s,3300,%s,%s,NULL,NULL)',
                               (entry['menuId'], entry['name'], entry['servingUpdatedAt'], entry['servingUpdatedAt']))
            migration = Path(__file__).resolve().parents[3] / 'batch/src/main/resources/db/dataops-migration/V20261129060000__menu_price_update_source.sql'
            cursor.execute(migration.read_text())
        self.db.commit()

    def tearDown(self):
        self.reader.close(); self.db.close()
        with self.admin.cursor() as cursor:
            cursor.execute(sql.SQL('DROP DATABASE {} WITH (FORCE)').format(sql.Identifier(self.database)))
        self.admin.close()

    def scalar(self, query):
        try:
            with self.db.cursor() as cursor:
                cursor.execute(query)
                return cursor.fetchone()[0]
        finally:
            self.db.rollback()

    def mutate(self, query):
        with self.db.cursor() as cursor:
            cursor.execute(query)
        self.db.commit()

    def register(self, *, execute=True, schedule=False, digest='a' * 64):
        return adoption.register(self.db, self.reader, self.reviewed, digest,
                                 execute=execute, schedule_refresh=schedule)

    def assert_no_policy_writes(self):
        self.assertEqual(self.scalar('SELECT count(*) FROM menu_price_update_source'), 0)
        self.assertEqual(self.scalar('SELECT count(*) FROM menu_price_source_evidence'), 0)
        self.assertEqual(self.scalar('SELECT count(*) FROM store_field_provenance'), 0)
        self.assertEqual(self.scalar('SELECT sum(price) FROM menu'), 6600)
        self.assertEqual(str(self.scalar('SELECT next_due_at FROM store_sync_state')), '2030-01-01 00:00:00')

    def test_dry_run_rolls_back_policy_audit_and_explicit_schedule(self):
        result = self.register(execute=False, schedule=True)
        self.assertEqual(result['registered'], 2)
        self.assert_no_policy_writes()

    def test_registration_is_price_only_idempotent_and_never_writes_serving_or_provenance(self):
        result = self.register()
        self.assertEqual(result['registered'], 2)
        self.assertEqual(result['latest_prices'], {7: 3500, 8: 3500})
        self.assertEqual(self.register()['already_registered'], 2)
        self.assertEqual(self.scalar('SELECT count(*) FROM menu_price_update_source'), 2)
        self.assertEqual(self.scalar('SELECT count(*) FROM menu_price_source_evidence'), 1)
        self.assertEqual(self.scalar("SELECT count(*) FROM menu_price_update_source WHERE evidence ? 'bundle'"), 0)
        self.assertEqual(self.scalar('SELECT count(*) FROM store_field_provenance'), 0)
        self.assertEqual(self.scalar('SELECT sum(price) FROM menu'), 6600)
        self.assertEqual(self.scalar('SELECT count(*) FROM menu WHERE created_at=updated_at'), 2)
        self.assertEqual(str(self.scalar('SELECT next_due_at FROM store_sync_state')), '2030-01-01 00:00:00')

    def test_an_already_classified_menu_can_register_with_the_reviewed_current_revision(self):
        self.mutate("UPDATE menu SET created_at=created_at-interval '1 day'")
        self.assertEqual(self.register()['registered'], 2)

    def test_different_evidence_cannot_reuse_an_existing_digest(self):
        self.register()
        self.mutate("UPDATE menu_price_source_evidence SET bundle='{}'")
        with self.assertRaisesRegex(ValueError, 'evidence bundle differs'):
            self.register()

    def test_explicit_schedule_only_moves_due_after_all_registration_checks(self):
        self.register(schedule=True)
        self.assertLess(abs(self.scalar("SELECT extract(epoch FROM next_due_at-timezone('Asia/Seoul',now())) FROM store_sync_state")), 5)

    def test_one_changed_menu_rolls_back_the_other_registration_and_schedule(self):
        self.mutate("UPDATE menu SET updated_at=updated_at+interval '1 second' WHERE id=8")
        with self.assertRaisesRegex(ValueError, 'baseline'):
            self.register(schedule=True)
        self.assert_no_policy_writes()

    def test_repeated_registration_does_not_skip_serving_or_audit_validation(self):
        self.register()
        self.mutate("UPDATE menu_price_update_source SET evidence='{}'")
        with self.assertRaisesRegex(ValueError, 'audit differs'):
            self.register()
        self.mutate('UPDATE menu SET created_by_member_id=9 WHERE id=7')
        with self.assertRaisesRegex(ValueError, 'protected'):
            self.register()

    def test_existing_source_and_user_or_deleted_menu_are_protected(self):
        for mutation in (
            "INSERT INTO store_field_provenance VALUES(1,'menu.7','USER',NULL)",
            "INSERT INTO store_field_provenance VALUES(1,'menu.7.price','BAEMIN',NULL)",
            'UPDATE menu SET created_by_member_id=99 WHERE id=7',
            'UPDATE menu SET deleted_at=now() WHERE id=7',
        ):
            with self.subTest(mutation=mutation):
                self.mutate(mutation)
                with self.assertRaises(ValueError): self.register()
                self.assertEqual(self.scalar('SELECT count(*) FROM menu_price_update_source'), 0)
                self.mutate('DELETE FROM store_field_provenance; UPDATE menu SET created_by_member_id=NULL,deleted_at=NULL')

    def test_duplicate_serving_name_cannot_be_assigned_by_name_alone(self):
        self.mutate("INSERT INTO menu SELECT 99,store_id,'초코 마카롱',price,created_at,updated_at,NULL,NULL FROM menu WHERE id=7")
        with self.assertRaisesRegex(ValueError, 'ambiguous'):
            self.register()
        self.assertEqual(self.scalar('SELECT count(*) FROM menu_price_update_source'), 0)

    def test_active_lease_refresh_pending_or_unknown_proposal_blocks_registration(self):
        mutations = (
            "UPDATE store_sync_state SET last_attempt_at=timezone('Asia/Seoul',now())",
            "UPDATE store_sync_state SET refresh_run_id='00000000-0000-4000-8000-000000000001'",
            "INSERT INTO refresh_run_item VALUES(1,'PENDING')",
            "INSERT INTO change_proposal VALUES(1,'menu.7.price','UNKNOWN')",
        )
        for mutation in mutations:
            with self.subTest(mutation=mutation):
                self.mutate(mutation)
                with self.assertRaises(ValueError): self.register()
                self.assert_no_policy_writes()
                self.mutate('UPDATE store_sync_state SET last_attempt_at=NULL,refresh_run_id=NULL; DELETE FROM refresh_run_item; DELETE FROM change_proposal')

    def test_concurrent_store_barrier_or_claim_lock_prevents_registration(self):
        with psycopg2.connect(self.dsn, dbname=self.database) as other:
            with other.cursor() as cursor:
                cursor.execute('SELECT pg_advisory_xact_lock(%s)', (-(1 << 63) | 1,))
                with self.assertRaisesRegex(ValueError, 'busy'): self.register()
        with psycopg2.connect(self.dsn, dbname=self.database) as other:
            with other.cursor() as cursor:
                cursor.execute('SELECT * FROM store_sync_state FOR UPDATE')
                with self.assertRaises(psycopg2.errors.LockNotAvailable): self.register()
        self.assert_no_policy_writes()

    def test_stale_capture_digest_mutation_and_changed_source_id_are_rejected(self):
        self.mutate("INSERT INTO response_capture SELECT 'newer',store_id,source,external_id,observed_at,received_at+interval '1 second',payload,payload_digest,'RECEIVED',false,NULL FROM response_capture")
        with self.assertRaisesRegex(ValueError, 'no longer latest'): self.register()
        self.mutate("DELETE FROM response_capture WHERE capture_id='newer'; UPDATE response_capture SET payload=payload||' '")
        with self.assertRaisesRegex(ValueError, 'raw digest'): self.register()
        changed = raw((3500, 3500)); changed['menu1']['menuId'] = 'other-id'
        text = payload_text(changed); digest = hashlib.sha256(text.encode()).hexdigest()
        with self.db.cursor() as cursor:
            cursor.execute('UPDATE response_capture SET payload=%s,payload_digest=%s', (text, digest))
        self.db.commit()
        self.reviewed['latestSnapshot']['payloadDigest'] = digest
        with self.assertRaisesRegex(ValueError, 'unique root'): self.register()
        self.assert_no_policy_writes()


if __name__ == '__main__':
    unittest.main()
