"""Generate public synthetic inputs; never read a service database or external website."""
import json
from pathlib import Path


def fixture():
    rows = []
    for index in range(1, 21):
        place = str(9900000 + index)
        kind = 'ready' if index <= 16 else ('not_provided' if index <= 18 else 'structure_changed')
        root_key = 'placeDetail(' + json.dumps({'input': {'id': place}}, separators=(',', ':')) + ')'
        menus = {'items': [{'__ref': 'PlaceMenuItem:bread'}], 'menuCount': 1}
        payload = {
            'PlaceDetailBase:' + place: {'id': place, 'name': f'실험빵집{index:02}',
                                        'phone': f'02-0001-{index:04}'},
            'ROOT_QUERY': {root_key: {'placeMenus': None if kind == 'not_provided' else menus,
                                      'newBusinessHours': None}},
        }
        if kind != 'not_provided':
            payload['PlaceMenuItem:bread'] = {
                'id': 'bread', '__typename': 'PlaceMenuItem', 'name': '소금빵',
                'price': '3000' if kind == 'structure_changed' else {'displayText': '3,000원'},
                'images': [],
            }
        rows.append(dict(store_id=9000000 + index, place_id=place, kind=kind,
                         name=f'실험빵집{index:02}', initial_phone=f'02-0000-{index:04}',
                         expected_phone=f'02-{0 if kind == "structure_changed" else 1:04}-{index:04}',
                         expected_menu_name='소금빵' if index <= 16 else '식빵',
                         expected_menu_price=3000 if index <= 16 else 2000, payload=payload))
    return {'version': 'synthetic-refresh-v01-1', 'description': '20 synthetic stores: 16 ready, 2 null menus, 2 unsupported menu prices; no real business or member data', 'stores': rows}


if __name__ == '__main__':
    path = Path(__file__).with_name('input.json')
    path.write_text(json.dumps(fixture(), ensure_ascii=False, indent=2) + '\n')
