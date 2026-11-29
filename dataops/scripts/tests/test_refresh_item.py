import hashlib
import json
import os
from pathlib import Path
import tempfile
import unittest
import sys
from unittest.mock import patch
sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import refresh_item
from capture_spool import CaptureSpool, encoded


class RefreshItemTest(unittest.TestCase):
    def test_collection_retains_original_without_submission_or_acknowledgement(self):
        with tempfile.TemporaryDirectory() as directory, patch.dict(os.environ, {'DATAOPS_CAPTURE_DIR': directory}), \
                patch.object(refresh_item.sync_worker, 'safe_server'), \
                patch.object(refresh_item.time, 'sleep') as sleep, \
                patch.object(refresh_item.sync_worker, 'fetch_place',
                             return_value=refresh_item.sync_worker.FetchResult({'original': True}, False, 'SUCCESS')) as fetch, \
                patch.object(refresh_item.sync_worker, 'submit_retained') as submit:
            request = dict(storeId=1, source='NAVER', externalId='2',
                           observationId='00000000-0000-0000-0000-000000000001', attemptSeq=3)
            target = Path(directory) / 'collection-result.txt'
            refresh_item.execute('http://localhost', request, target, phase='collect')

            spool = CaptureSpool()
            original = spool.read(spool.path(request['observationId']))
            self.assertEqual(original['state'], 'PENDING')
            self.assertNotIn('receipt', original)
            self.assertEqual(original['request']['payload'], {'original': True})
            self.assertEqual(json.loads(target.read_text()), {
                'captureId': request['observationId'], 'storeId': 1, 'attemptSeq': 3,
                'requestDigest': original['request_digest'], 'collected': True})
            fetch.assert_called_once_with('2')
            submit.assert_not_called()
            sleep.assert_called_once_with(refresh_item.sync_worker.REQUEST_INTERVAL_SECONDS)

            refresh_item.execute('http://localhost', request, target, phase='collect')
            self.assertEqual(spool.read(spool.path(request['observationId'])), original)
            self.assertEqual(fetch.call_count, 1)
            self.assertEqual(sleep.call_count, 1)
            submit.assert_not_called()

    def test_submission_uses_collected_identity_and_reconciles_existing_ack_without_refetch(self):
        with tempfile.TemporaryDirectory() as directory, patch.dict(os.environ, {'DATAOPS_CAPTURE_DIR': directory}), \
                patch.object(refresh_item.sync_worker, 'safe_server'), \
                patch.object(refresh_item.time, 'sleep'), \
                patch.object(refresh_item.sync_worker, 'fetch_place',
                             return_value=refresh_item.sync_worker.FetchResult({'original': True}, False, 'SUCCESS')) as fetch:
            request = dict(storeId=1, source='NAVER', externalId='2',
                           observationId='00000000-0000-0000-0000-000000000001', attemptSeq=3)
            refresh_item.execute('http://localhost', request, Path(directory) / 'collected.txt', phase='collect')
            spool = CaptureSpool()
            original = spool.read(spool.path(request['observationId']))
            receipt = {'captureId': request['observationId'], 'assessment': 'READY'}
            with patch.object(refresh_item.sync_worker, 'submit_retained', return_value=receipt) as submit:
                target = Path(directory) / 'applied.txt'
                for _ in range(2):
                    refresh_item.execute('http://localhost', request, target, phase='submit',
                                         expected_digest=original['request_digest'])
                    self.assertEqual(submit.call_args.args[1]['request'], original['request'])
                    self.assertEqual(submit.call_args.args[1]['request_digest'], original['request_digest'])
                    self.assertEqual(json.loads(target.read_text()), receipt)
                self.assertEqual(submit.call_count, 2)
            fetch.assert_called_once()

    def test_submission_rejects_changed_original_even_when_its_replacement_digest_is_valid(self):
        with tempfile.TemporaryDirectory() as directory, patch.dict(os.environ, {'DATAOPS_CAPTURE_DIR': directory}), \
                patch.object(refresh_item.sync_worker, 'safe_server') as capabilities, \
                patch.object(refresh_item.sync_worker, 'fetch_place') as fetch, \
                patch.object(refresh_item.sync_worker, 'submit_retained') as submit:
            request = dict(storeId=1, source='NAVER', externalId='2',
                           observationId='00000000-0000-0000-0000-000000000001', attemptSeq=3)
            spool = CaptureSpool()
            body = {**request, 'observedAt': '2026-11-29T00:00:00Z', 'payload': {'original': True}}
            original = spool.retain(request['observationId'], body, {})
            expected_digest = original['request_digest']
            original['request']['payload'] = {'replaced': True}
            original['request_digest'] = hashlib.sha256(encoded(original['request'])).hexdigest()
            spool.save(original)
            self.assertNotEqual(spool.read(spool.path(request['observationId']))['request_digest'], expected_digest)

            target = Path(directory) / 'result.txt'
            with self.assertRaisesRegex(ValueError, 'changed before submission'):
                refresh_item.execute('http://localhost', request, target, phase='submit',
                                     expected_digest=expected_digest)
            self.assertFalse(target.exists())
            self.assertEqual(spool.read(spool.path(request['observationId']))['state'], 'PENDING')
            capabilities.assert_not_called()
            fetch.assert_not_called()
            submit.assert_not_called()

    def test_submission_without_retained_original_refuses_collection_and_writes_no_receipt(self):
        with tempfile.TemporaryDirectory() as directory, patch.dict(os.environ, {'DATAOPS_CAPTURE_DIR': directory}), \
                patch.object(refresh_item.sync_worker, 'safe_server'), \
                patch.object(refresh_item.sync_worker, 'fetch_place') as fetch, \
                patch.object(refresh_item.sync_worker, 'submit_retained') as submit:
            request = dict(storeId=1, source='NAVER', externalId='2',
                           observationId='00000000-0000-0000-0000-000000000001', attemptSeq=3)
            target = Path(directory) / 'result.txt'
            with self.assertRaisesRegex(RuntimeError, 'refusing refetch'):
                refresh_item.execute('http://localhost', request, target, phase='submit')
            self.assertFalse(target.exists())
            fetch.assert_not_called()
            submit.assert_not_called()

    def test_split_phases_reject_retained_identity_changes_and_unusable_payload(self):
        for phase in ('collect', 'submit'):
            for invalid in ('attempt', 'payload', 'digest'):
                with self.subTest(phase=phase, invalid=invalid), tempfile.TemporaryDirectory() as directory, \
                        patch.dict(os.environ, {'DATAOPS_CAPTURE_DIR': directory}), \
                        patch.object(refresh_item.sync_worker, 'safe_server'), \
                        patch.object(refresh_item.sync_worker, 'fetch_place') as fetch, \
                        patch.object(refresh_item.sync_worker, 'submit_retained') as submit:
                    request = dict(storeId=1, source='NAVER', externalId='2',
                                   observationId='00000000-0000-0000-0000-000000000001', attemptSeq=3)
                    body = {**request, 'observedAt': '2026-11-29T00:00:00Z',
                            'payload': None if invalid == 'payload' else {'original': True}}
                    spool = CaptureSpool()
                    original = spool.retain(request['observationId'], body, {})
                    if invalid == 'attempt':
                        request['attemptSeq'] = 4
                    elif invalid == 'digest':
                        original['request']['payload'] = {'tampered': True}
                        spool.save(original)
                    target = Path(directory) / 'result.txt'
                    with self.assertRaises(ValueError):
                        refresh_item.execute('http://localhost', request, target, phase=phase)
                    self.assertFalse(target.exists())
                    fetch.assert_not_called()
                    submit.assert_not_called()

    def test_renewal_persists_only_the_committed_next_identity(self):
        from unittest.mock import Mock
        request={'runId':'run','ordinal':8,'captureId':'old','attemptSeq':1,'receipt':{'assessment':'READY'}}
        reply=Mock();reply.json.return_value={'data':{'previousCaptureId':'old','captureId':'new','attemptSeq':2,'replayed':True}}
        with tempfile.TemporaryDirectory() as directory, patch.object(refresh_item.sync_worker,'safe_server'), \
                patch.object(refresh_item,'server_headers',return_value={'X-Dataops-Key':'local'}), \
                patch.object(refresh_item.requests,'post',return_value=reply) as post:
            target=Path(directory)/'renew.json'
            refresh_item.renew_expired('http://localhost',request,target)
            self.assertEqual(json.loads(target.read_text())['captureId'],'new')
            self.assertEqual(post.call_args.kwargs['json'],{key:request[key] for key in ('captureId','attemptSeq','receipt')})
            reply.json.return_value={'data':{'previousCaptureId':'other','captureId':'new','attemptSeq':2}}
            with self.assertRaises(ValueError):refresh_item.renew_expired('http://localhost',request,Path(directory)/'bad.json')
            self.assertFalse((Path(directory)/'bad.json').exists())

    def test_regular_collection_preserves_exhausted_recovery_budget(self):
        from datetime import datetime, timezone
        with tempfile.TemporaryDirectory() as directory, patch.dict(os.environ, {'DATAOPS_CAPTURE_DIR': directory}):
            spool = CaptureSpool()
            old_id='00000000-0000-0000-0000-000000000002'
            new_id='00000000-0000-0000-0000-000000000003'
            old=spool.retain(old_id,dict(storeId=1,source='NAVER',externalId='2',observationId=old_id,attemptSeq=1,
                observedAt=datetime.now(timezone.utc).isoformat(),payload={}),{},recovery=dict(originCaptureId=old_id,
                startedAt=1,nextAttemptAt=2,attempts=3,status='EXPIRED',reasons=['VALUE_DRIFTED']))
            held={'captureId':old_id,'assessment':'READY','automaticApply':{'held':1,'items':[{'status':'HELD','reason':'VALUE_DRIFTED'}]}}
            spool.acknowledge(old,held)
            request=dict(storeId=1,source='NAVER',externalId='2',observationId=new_id,attemptSeq=2)
            context_dir=Path(directory)/'context'
            context_dir.mkdir()
            unrelated=context_dir/'00000000-0000-0000-0000-000000000004.json'
            unrelated.write_text(json.dumps({'identity':dict(storeId=9,source='NAVER',externalId='10'),
                                            'recovery':None},indent=2))
            os.utime(unrelated,ns=(1_000_000_000,1_000_000_000))
            unchanged=(unrelated.read_bytes(),unrelated.stat().st_mtime_ns)
            with patch.object(refresh_item.sync_worker,'safe_server'), patch.object(refresh_item.time,'sleep'), \
                 patch.object(refresh_item.sync_worker,'fetch_place',return_value=refresh_item.sync_worker.FetchResult({},False,'SUCCESS')), \
                 patch.object(refresh_item.sync_worker,'submit_retained',return_value={**held,'captureId':new_id}):
                for _ in range(2):
                    refresh_item.prepare_context([request],context_dir)
                    context=json.loads((context_dir/f'{new_id}.json').read_text())
                    self.assertEqual(context['identity'],dict(storeId=1,source='NAVER',externalId='2'))
                    self.assertEqual(tuple(context['recovery'][key] for key in
                                           ('parentCaptureId','originCaptureId','attempts','startedAt')), (old_id,old_id,3,1))
                    self.assertEqual((unrelated.read_bytes(),unrelated.stat().st_mtime_ns),unchanged)
                with patch.object(refresh_item.HoldRecovery, '__init__', autospec=True, side_effect=lambda instance, spool, now, scan: (
                        setattr(instance,'spool',spool),setattr(instance,'latest',{}))[-1]) as initialize:
                    refresh_item.execute('http://localhost',request,Path(directory)/'receipt.txt',context_dir/f'{new_id}.json')
                    self.assertFalse(initialize.call_args.kwargs['scan'])
            recovery=spool.read(spool.path(new_id))['recovery']
            self.assertEqual((recovery['parentCaptureId'],recovery['originCaptureId'],recovery['attempts'],recovery['startedAt']),
                             (old_id,old_id,3,1))
            self.assertEqual(recovery['status'],'EXPIRED')

    def test_replay_preserves_capture_without_refetch_after_lost_ack(self):
        with tempfile.TemporaryDirectory() as directory, patch.dict(os.environ, {'DATAOPS_CAPTURE_DIR': directory}):
            request = dict(storeId=1, source='NAVER', externalId='2', observationId='00000000-0000-0000-0000-000000000001', attemptSeq=3)
            body = {**request, 'observedAt': '2026-11-29T00:00:00Z', 'payload': {'original': True}}
            CaptureSpool().retain(request['observationId'], body, {})
            receipt = {'captureId': request['observationId'], 'assessment': 'READY'}
            with patch.object(refresh_item.sync_worker, 'safe_server'), patch.object(refresh_item.sync_worker, 'fetch_place') as fetch, patch.object(refresh_item.sync_worker, 'submit_retained', return_value=receipt) as submit:
                refresh_item.execute('http://localhost', request, Path(directory)/'result.txt')
                fetch.assert_not_called()
                self.assertEqual(submit.call_args.args[1]['request'], body)
                self.assertEqual(json.loads((Path(directory)/'result.txt').read_text()), receipt)
                refresh_item.execute('http://localhost', request, Path(directory)/'result.txt')
                self.assertEqual(submit.call_count, 2)  # PENDING work reconciles even an existing local receipt.
                fetch.assert_not_called()

    def test_cli_distinguishes_blocked_collection_from_other_fetch_failures(self):
        with tempfile.TemporaryDirectory() as directory, patch.dict(os.environ, {'DATAOPS_CAPTURE_DIR': directory}), \
                patch.object(refresh_item, 'watch_coordinator'), patch.object(refresh_item.sync_worker, 'safe_server'), \
                patch.object(refresh_item.sync_worker, 'submit_retained') as submit:
            root = Path(directory)
            request = dict(storeId=1, source='NAVER', externalId='2', observationId='00000000-0000-0000-0000-000000000001', attemptSeq=1)
            (root/'request').write_text(json.dumps(request))
            (root/'context').write_text(json.dumps({'identity':{key:request[key] for key in ('storeId','source','externalId')},'recovery':{}}))
            argv = ['refresh_item.py','--server','http://localhost','--request',str(root/'request'),
                    '--receipt',str(root/'receipt'),'--context-file',str(root/'context')]
            for blocked, kind, expected in [(True,'BLOCKED',3),(False,'BLOCKED',3),(False,'HTTP_ERROR',1)]:
                with self.subTest(kind=kind,blocked=blocked), patch.object(sys,'argv',argv), \
                        patch.object(refresh_item.sync_worker,'fetch_place',return_value=refresh_item.sync_worker.FetchResult(None,blocked,kind)):
                    self.assertEqual(refresh_item.main(),expected)
                    self.assertFalse((root/'receipt').exists())
            submit.assert_not_called()

    def test_unusable_fetch_remains_incomplete_and_is_not_submitted(self):
        with tempfile.TemporaryDirectory() as directory, patch.dict(os.environ, {'DATAOPS_CAPTURE_DIR': directory}):
            request = dict(storeId=1, source='NAVER', externalId='2', observationId='00000000-0000-0000-0000-000000000001', attemptSeq=3)
            with patch.object(refresh_item.sync_worker, 'safe_server'), patch.object(refresh_item.sync_worker, 'fetch_place', return_value=refresh_item.sync_worker.FetchResult(None,True,'BLOCKED')), patch.object(refresh_item.sync_worker, 'submit_retained') as submit:
                with self.assertRaises(RuntimeError): refresh_item.execute('http://localhost',request,Path(directory)/'result.txt')
                submit.assert_not_called()
                self.assertFalse((Path(directory)/'result.txt').exists())


if __name__ == '__main__': unittest.main()
