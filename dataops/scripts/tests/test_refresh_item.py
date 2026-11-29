import json
import os
from pathlib import Path
import tempfile
import unittest
import sys
from unittest.mock import patch
sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import refresh_item
from capture_spool import CaptureSpool


class RefreshItemTest(unittest.TestCase):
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
            with patch.object(refresh_item.sync_worker,'safe_server'), patch.object(refresh_item.time,'sleep'), \
                 patch.object(refresh_item.sync_worker,'fetch_place',return_value=refresh_item.sync_worker.FetchResult({},False,'SUCCESS')), \
                 patch.object(refresh_item.sync_worker,'submit_retained',return_value={**held,'captureId':new_id}):
                refresh_item.prepare_context([request],Path(directory)/'context')
                with patch.object(refresh_item.HoldRecovery, '__init__', autospec=True, side_effect=lambda instance, spool, now, scan: (
                        setattr(instance,'spool',spool),setattr(instance,'latest',{}))[-1]) as initialize:
                    refresh_item.execute('http://localhost',request,Path(directory)/'receipt.txt',Path(directory)/'context'/f'{new_id}.json')
                    self.assertFalse(initialize.call_args.kwargs['scan'])
            recovery=spool.read(spool.path(new_id))['recovery']
            self.assertEqual((recovery['originCaptureId'],recovery['attempts'],recovery['startedAt']), (old_id,3,1))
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

    def test_unusable_fetch_remains_incomplete_and_is_not_submitted(self):
        with tempfile.TemporaryDirectory() as directory, patch.dict(os.environ, {'DATAOPS_CAPTURE_DIR': directory}):
            request = dict(storeId=1, source='NAVER', externalId='2', observationId='00000000-0000-0000-0000-000000000001', attemptSeq=3)
            with patch.object(refresh_item.sync_worker, 'safe_server'), patch.object(refresh_item.sync_worker, 'fetch_place', return_value=refresh_item.sync_worker.FetchResult(None,True,'BLOCKED')), patch.object(refresh_item.sync_worker, 'submit_retained') as submit:
                with self.assertRaises(RuntimeError): refresh_item.execute('http://localhost',request,Path(directory)/'result.txt')
                submit.assert_not_called()
                self.assertFalse((Path(directory)/'result.txt').exists())


if __name__ == '__main__': unittest.main()
