"""메뉴 이미지 요청을 재전송하고 실제 처리·정리 완료를 확인한다."""
import os
import time
from urllib.parse import urlparse

import requests

from dataops_server import server_headers


def configuration():
    enabled = os.environ.get('DATAOPS_IMAGE_SYNC_ENABLED', 'false')
    if enabled not in ('true', 'false'):
        raise ValueError('DATAOPS_IMAGE_SYNC_ENABLED must be true or false')
    if enabled == 'false':
        return None
    base = os.environ.get('WAS_SERVER_URL', '').rstrip('/')
    parsed = urlparse(base)
    local = parsed.scheme == 'http' and parsed.hostname in ('127.0.0.1', 'localhost')
    if ((parsed.scheme != 'https' and not local) or not parsed.hostname or parsed.username
            or parsed.password or parsed.query or parsed.fragment or parsed.path not in ('', '/')):
        raise ValueError('WAS_SERVER_URL must be an HTTPS origin (HTTP is local-only)')
    key = os.environ.get('DATAOPS_IMAGE_SYNC_API_KEY', '').strip()
    if len(key) < 32 or key == os.environ.get('ADMIN_API_KEY'):
        raise ValueError('A separate image sync API key of at least 32 characters is required')
    return base + '/internal/dataops/menu-images', {'X-DataOps-Image-Key': key}


def _body(response, allowed):
    response.raise_for_status()
    if response.status_code not in allowed:
        raise RuntimeError('Unexpected image API response; redirects are refused')
    return response.json()


def _verify(receipt, request):
    if (receipt.get('requestId') != request['requestId'] or receipt.get('menuId') != request['menuId']
            or receipt.get('status') not in ('QUEUED', 'WAITING', 'RETRY', 'CLEANUP', 'COMPLETED', 'HELD', 'SUPERSEDED')
            or any(type(receipt.get(key)) is not int or receipt[key] < 0 for key in ('prepared', 'ready', 'cleanupPending'))):
        raise ValueError('Image receipt does not match the request')
    if receipt['status'] == 'COMPLETED' and (receipt['prepared'] != len(request['sourceUrls'])
                                            or receipt['ready'] != len(request['sourceUrls'])):
        raise ValueError('Image completion does not confirm all requested images')
    return receipt


def synchronize(server, capture_id, timeout_seconds=120, poll_seconds=2):
    configured = configuration()
    if configured is None:
        return None
    endpoint, headers = configured
    plan = _body(requests.post(f'{server}/api/snapshots/{capture_id}/image-plan',
                              headers=server_headers(), timeout=30, allow_redirects=False), (200,))['data']
    if (plan.get('captureId') != capture_id or not isinstance(plan.get('requests'), list)
            or not isinstance(plan.get('holds'), list)):
        raise ValueError('Image plan does not match the observation')
    results = {}
    pending = {}
    for request in plan['requests']:
        request_id = request['requestId']
        if request_id in pending:
            raise ValueError('Duplicate request identity in image plan')
        receipt = _verify(_body(requests.post(endpoint, headers=headers, json=request, timeout=30,
                                              allow_redirects=False), (200, 202)), request)
        results[request_id] = receipt
        pending[request_id] = request
    deadline = time.monotonic() + timeout_seconds
    while pending:
        for request_id, request in list(pending.items()):
            receipt = results[request_id]
            if receipt['status'] in ('COMPLETED', 'HELD', 'SUPERSEDED') and receipt['cleanupPending'] == 0:
                del pending[request_id]
                continue
            results[request_id] = _verify(_body(requests.get(f'{endpoint}/{request_id}', headers=headers,
                                                            timeout=15, allow_redirects=False), (200,)), request)
            refreshed = results[request_id]
            if refreshed['status'] in ('COMPLETED', 'HELD', 'SUPERSEDED') and refreshed['cleanupPending'] == 0:
                del pending[request_id]
        if pending:
            if time.monotonic() >= deadline:
                raise RuntimeError('Images are still pending; restart resumes the same requests')
            time.sleep(poll_seconds)
    receipts = list(results.values())
    return {'captureId': capture_id, 'requested': len(receipts),
            'completed': sum(receipt['status'] == 'COMPLETED' for receipt in receipts),
            'held': sum(hold.get('reason') != 'IMAGE_NOT_PROVIDED' for hold in plan['holds'])
                    + sum(receipt['status'] in ('HELD', 'SUPERSEDED') for receipt in receipts),
            'notProvided': sum(hold.get('reason') == 'IMAGE_NOT_PROVIDED' for hold in plan['holds']),
            'pending': 0, 'reason': plan.get('reason'), 'holds': plan['holds'], 'items': receipts}
