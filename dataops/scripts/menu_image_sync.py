"""메뉴·가게 이미지 요청을 보내고 백엔드에 저장된 요청의 접수 영수증을 확인한다."""
import os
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
    identity = 'menuId' if 'menuId' in request else 'storeId'
    if (receipt.get('requestId') != request['requestId'] or receipt.get(identity) != request[identity]
            or receipt.get('status') not in ('QUEUED', 'WAITING', 'RETRY', 'CLEANUP', 'COMPLETED', 'HELD', 'SUPERSEDED')
            or any(type(receipt.get(key)) is not int or receipt[key] < 0 for key in ('prepared', 'ready', 'cleanupPending'))):
        raise ValueError('Image receipt does not match the request')
    if receipt['status'] == 'COMPLETED' and (receipt['prepared'] != len(request['sourceUrls'])
                                            or receipt['ready'] != len(request['sourceUrls'])):
        raise ValueError('Image completion does not confirm all requested images')
    return receipt


def _pending(receipt):
    return receipt['status'] not in ('COMPLETED', 'HELD', 'SUPERSEDED') or receipt['cleanupPending'] > 0


def _counts(receipts, holds):
    terminal = [receipt for receipt in receipts if not _pending(receipt)]
    return {'requested': len(receipts), 'pending': len(receipts) - len(terminal),
            'completed': sum(receipt['status'] == 'COMPLETED' for receipt in terminal),
            'held': sum(hold.get('reason') != 'IMAGE_NOT_PROVIDED' for hold in holds)
                    + sum(receipt['status'] in ('HELD', 'SUPERSEDED') for receipt in terminal),
            'notProvided': sum(hold.get('reason') == 'IMAGE_NOT_PROVIDED' for hold in holds)}


def submit_requests(server, capture_id):
    configured = configuration()
    if configured is None:
        return None
    endpoint, headers = configured
    plan = _body(requests.post(f'{server}/api/snapshots/{capture_id}/image-plan',
                              headers=server_headers(), timeout=30, allow_redirects=False), (200,))['data']
    if (plan.get('captureId') != capture_id or not isinstance(plan.get('requests'), list)
            or not isinstance(plan.get('holds'), list)):
        raise ValueError('Image plan does not match the observation')
    if plan.get('reason') == 'STALE_OBSERVATION':
        raise RuntimeError('Stale image observation has no saved plan; recollection is required')
    if not isinstance(plan.get('storeRequests', []), list) or not isinstance(plan.get('storeHolds', []), list):
        raise ValueError('Invalid store image plan')
    results = {}
    operations = [(request, endpoint, 'MENU') for request in plan['requests']]
    operations += [(request, endpoint.replace('/menu-images', '/store-images'), 'STORE')
                   for request in plan.get('storeRequests', [])]
    for request, target_endpoint, target in operations:
        request_id = request['requestId']
        if not isinstance(request_id, str) or not request_id:
            raise ValueError('Missing request identity in image plan')
        if request_id in results:
            raise ValueError('Duplicate request identity in image plan')
        receipt = _verify(_body(requests.post(target_endpoint, headers=headers, json=request, timeout=30,
                                              allow_redirects=False), (200, 202)), request)
        results[request_id] = {**receipt, 'targetType': target}
    receipts = list(results.values())
    all_holds = [dict(hold, targetType='MENU') for hold in plan['holds']]
    all_holds += [dict(hold, targetType='STORE') for hold in plan.get('storeHolds', [])]
    if plan.get('reason'):
        all_holds.append({'targetType': 'MENU', 'reason': plan['reason']})
    by_target = {target.lower(): _counts([r for r in receipts if r['targetType'] == target],
                                        [h for h in all_holds if h['targetType'] == target])
                 for target in ('MENU', 'STORE')}
    return {'captureId': capture_id, **_counts(receipts, all_holds), 'byTarget': by_target,
            'reason': plan.get('reason'), 'holds': all_holds, 'items': receipts}
