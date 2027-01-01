#!/usr/bin/env python3
"""
只读区域公开进度提取片段（P1-B-rev2，对齐 RegionLedger.java / RegionPublicExporter.java 及
WEB-GUIDE-INTEGRATION-CONTRACT.md）。
严格不发布、不修改正式服 guide/；仅供后续审核通过后接入 guide/refresh_status.py。

已对齐真实 Java 账本键、运行时导出与 fail-closed 契约：
- global.paused（非 paused）
- region.<rid>.operational（ACTIVE / PAUSED / FAULT_PAUSED，非 ACTIVE 视为阻塞）
- region.<rid>.transition（NONE / REQUESTED / APPLYING，任何非 NONE 过渡态视为阻塞并关闭 restored_features）
- region.<rid>.machine.<gkey>.<x_y_z>=ACTIVE:...（受 install_slots 约束，上限 target）
- 自动读取插件原子导出的 regions-public-status.json 并校验 schema=1、checked_at 新鲜度与时钟偏移：
  缺失 / 损坏 / 过期 / schema 不符 / 未核实 / 非 NONE 过渡态一律 fail closed，绝不默认 VERIFIED！

隐私与防剧透硬约束：
- 严禁读取或输出 name.* / contrib.* / receipt.* / ration.* / tx.* / discovered_by /
  managed_anchors / install_slots / fault_reason / npcs。
- UNDISCOVERED 且 hide_until_discovered=true 时强制匿名输出，coords=null，stage_goals=[]。
- 任意缺失/校验失败/schema!=1 均独立降级为 disabled / unavailable，绝不影响主战役 world.json。
"""
import json
import math
import re
import time
from pathlib import Path

try:
    import yaml
except ImportError:
    yaml = None

REGION_ID_RE = re.compile(r'^[a-z0-9_]{1,48}$')
ALLOWED_STATES = {'UNDISCOVERED', 'INVESTIGATING', 'REPAIRING', 'RESTORED'}
ALLOWED_OPERATIONAL = {'ACTIVE', 'PAUSED', 'FAULT_PAUSED'}
ALLOWED_TRANSITIONS = {'NONE', 'REQUESTED', 'APPLYING'}
ALLOWED_VERIFICATION = {'UNVERIFIED_STARTUP', 'WAITING_UNLOADED', 'VERIFIED', 'FAULT_MISMATCH'}
DEFAULT_MAX_AGE_SECONDS = 150
MAX_FUTURE_SKEW_SECONDS = 60


def read_props_readonly(path: Path) -> dict:
    """Java Properties.store 单次只读解析（适配 ATOMIC_MOVE 落盘文件）。"""
    def unescape(s: str) -> str:
        def conv(m):
            t = m.group(1)
            if t.startswith('u') and len(t) == 5:
                return chr(int(t[1:], 16))
            return {'t': '\t', 'r': '\r', 'n': '\n', 'f': '\f'}.get(t, t)
        return re.sub(r'\\(u[0-9a-fA-F]{4}|.)', conv, s)

    data = {}
    for line in path.read_text(encoding='iso-8859-1').splitlines():
        if not line or line.startswith(('#', '!')):
            continue
        if '=' not in line:
            raise ValueError('unsupported properties record')
        k, v = line.split('=', 1)
        data[unescape(k)] = unescape(v)
    return data


def _safe_int(val, default=0) -> int:
    try:
        n = int(str(val).strip())
        return n if n >= 0 else default
    except (TypeError, ValueError):
        return default


def _parse_bool(val, default=False) -> bool:
    if val is None:
        return default
    return str(val).strip().lower() == 'true'


def _install_slot_keys(gdef: dict) -> set:
    slots = gdef.get('install_slots')
    if not isinstance(slots, list) or not slots:
        return set()
    keys = set()
    for pos in slots:
        if isinstance(pos, list) and len(pos) == 3:
            try:
                keys.add(f'{int(pos[0])}_{int(pos[1])}_{int(pos[2])}')
            except (TypeError, ValueError):
                pass
    return keys


def _count_active_machines(props: dict, prefix: str, gkey: str, gdef: dict, target: int) -> int:
    """严格对齐 RegionLedger.activeMachineCoords / readyCount。"""
    mprefix = f'{prefix}machine.{gkey}.'
    allowed_slots = _install_slot_keys(gdef)
    active = 0
    for k, v in props.items():
        if not k.startswith(mprefix):
            continue
        if not str(v).startswith('ACTIVE:'):
            continue
        coord = k[len(mprefix):]
        if not allowed_slots or coord in allowed_slots:
            active += 1
    return min(target, active)


def load_runtime_export(wp_dir: Path, now_epoch_sec: float | None = None, max_age_seconds: int = DEFAULT_MAX_AGE_SECONDS) -> tuple[str, dict, dict]:
    """
    读取并严格校验插件原子导出的 regions-public-status.json。
    返回 (runtime_status, verification_states_map, transitions_map)。
    runtime_status 取值：'ok' | 'missing' | 'stale' | 'invalid' | 'unavailable' | 'disabled'
    """
    rt_path = wp_dir / 'regions-public-status.json'
    if not rt_path.is_file():
        return ('missing', {}, {})
    try:
        raw = json.loads(rt_path.read_text(encoding='utf-8'))
    except (OSError, ValueError, UnicodeDecodeError):
        return ('invalid', {}, {})
    if not isinstance(raw, dict) or raw.get('schema') != 1:
        return ('invalid', {}, {})
    checked_at = raw.get('checked_at')
    if not isinstance(checked_at, (int, float)) or isinstance(checked_at, bool) or not math.isfinite(checked_at):
        return ('invalid', {}, {})
    try:
        now = time.time() if now_epoch_sec is None else float(now_epoch_sec)
        file_max_age = raw.get('max_age_seconds')
        if (not math.isfinite(now) or not isinstance(max_age_seconds, (int, float))
            or isinstance(max_age_seconds, bool) or not math.isfinite(max_age_seconds) or max_age_seconds <= 0
            or not isinstance(file_max_age, (int, float)) or isinstance(file_max_age, bool)
            or not math.isfinite(file_max_age) or file_max_age <= 0):
            return ('invalid', {}, {})
        effective_max_age = min(max_age_seconds, file_max_age)
    except (ValueError, TypeError, OverflowError):
        return ('invalid', {}, {})
    age = now - float(checked_at)
    if age < -MAX_FUTURE_SKEW_SECONDS or age > effective_max_age:
        return ('stale', {}, {})
    rs = str(raw.get('regions_state', '')).strip().lower()
    if rs == 'disabled':
        return ('disabled', {}, {})
    if rs != 'ok':
        return ('unavailable', {}, {})
    items = raw.get('regions')
    if not isinstance(items, list):
        return ('invalid', {}, {})
    vs_map = {}
    tr_map = {}
    global_pause = raw.get('global_paused')
    if type(global_pause) is not bool: return ('invalid', {}, {})
    for item in items:
        if not isinstance(item, dict):
            continue
        rid = str(item.get('id', '')).strip()
        if not rid or rid.startswith('undiscovered_'):
            continue
        if not REGION_ID_RE.fullmatch(rid) or rid in vs_map:
            return ('invalid', {}, {})
        vs_raw = str(item.get('verification_state', '')).strip().upper()
        verified_flag = item.get('verified')
        st = str(item.get('state', '')).strip().upper()
        op = str(item.get('operational', '')).strip().upper()
        tr = str(item.get('transition', '')).strip().upper()
        paused = item.get('paused')
        valid = (st in ALLOWED_STATES and op in ALLOWED_OPERATIONAL and tr in ALLOWED_TRANSITIONS
                 and vs_raw in ALLOWED_VERIFICATION and type(verified_flag) is bool and type(paused) is bool)
        ready = valid and verified_flag is True and vs_raw == 'VERIFIED'
        vs_map[rid] = 'VERIFIED' if ready else vs_raw if valid and vs_raw != 'VERIFIED' else 'UNVERIFIED_STARTUP'
        tr_map[rid] = {'state': st, 'operational': op, 'transition': tr, 'paused': paused,
                       'global_paused': global_pause, 'valid': valid}
    return ('ok', vs_map, tr_map)


def _resolve_verification_fail_closed(verification_states: dict | None, runtime_status: str, rid: str) -> tuple[str, bool]:
    """
    严格 fail-closed：
    - 绝不默认返回 VERIFIED！
    - 当 runtime_status == 'stale' 且无显式映射时，返回 ('STALE', False)。
    - 当映射为 None / 缺失该区域 / 非法值时，一律返回 ('UNVERIFIED_STARTUP', False)。
    """
    if verification_states is None or not isinstance(verification_states, dict):
        return ('STALE' if runtime_status == 'stale' else 'UNVERIFIED_STARTUP', False)
    if rid not in verification_states:
        return ('STALE' if runtime_status == 'stale' else 'UNVERIFIED_STARTUP', False)
    vs = str(verification_states.get(rid, '')).strip().upper()
    if vs not in ALLOWED_VERIFICATION:
        return ('UNVERIFIED_STARTUP', False)
    return (vs, vs == 'VERIFIED')


def _region_projection(
    wp_dir: Path,
    world_era_zero_based: int,
    verification_states: dict | None = None,
    now_epoch_sec: float | None = None,
    max_age_seconds: int = DEFAULT_MAX_AGE_SECONDS,
) -> dict:
    """
    返回合并进 world.json 的公开区域字段：
      regions_state, regions_fresh, runtime_status, regions_summary (仅 ok 时), regions
    """
    cfg_path = wp_dir / 'regions.yml'
    ledger_path = wp_dir / 'regions-v1.properties'

    if yaml is None or not cfg_path.exists():
        return {'regions_state': 'disabled', 'regions_fresh': False, 'runtime_status': 'disabled', 'regions': []}

    try:
        cfg = yaml.safe_load(cfg_path.read_text(encoding='utf-8')) or {}
    except (OSError, ValueError, yaml.YAMLError):
        return {'regions_state': 'unavailable', 'regions_fresh': False, 'runtime_status': 'invalid', 'regions': []}

    if not isinstance(cfg, dict) or cfg.get('schema') != 1:
        return {'regions_state': 'unavailable', 'regions_fresh': False, 'runtime_status': 'invalid', 'regions': []}
    if not bool(cfg.get('enabled', False)):
        return {'regions_state': 'disabled', 'regions_fresh': False, 'runtime_status': 'disabled', 'regions': []}

    if not ledger_path.exists():
        return {'regions_state': 'unavailable', 'regions_fresh': False, 'runtime_status': 'missing_ledger', 'regions': []}
    try:
        props = read_props_readonly(ledger_path)
    except (OSError, ValueError, UnicodeDecodeError):
        return {'regions_state': 'unavailable', 'regions_fresh': False, 'runtime_status': 'invalid_ledger', 'regions': []}

    if props.get('schema') != '1' or _parse_bool(props.get('storage_fault'), False):
        return {'regions_state': 'unavailable', 'regions_fresh': False, 'runtime_status': 'invalid_ledger', 'regions': []}

    rt_transitions = {}
    if verification_states is None:
        rt_status, loaded_vs, rt_transitions = load_runtime_export(wp_dir, now_epoch_sec=now_epoch_sec, max_age_seconds=max_age_seconds)
        effective_vs = loaded_vs if rt_status == 'ok' else None
        regions_fresh = (rt_status == 'ok')
    else:
        rt_status = 'explicit'
        effective_vs = verification_states
        regions_fresh = True

    global_paused = _parse_bool(props.get('global.paused'), False)
    regions_cfg = cfg.get('regions') or {}
    if not isinstance(regions_cfg, dict):
        return {'regions_state': 'unavailable', 'regions_fresh': False, 'runtime_status': 'invalid', 'regions': []}

    out = []
    total_public = 0
    discovered = 0
    restored = 0
    hidden_idx = 0

    for rid, rdef in regions_cfg.items():
        if not isinstance(rdef, dict) or not REGION_ID_RE.match(str(rid)):
            continue
        if not bool(rdef.get('public', True)):
            continue
        total_public += 1

        rid_str = str(rid)
        prefix = f'region.{rid_str}.'
        state = str(props.get(prefix + 'state', 'UNDISCOVERED')).upper()
        if state not in ALLOWED_STATES:
            state = 'UNDISCOVERED'

        op_state = str(props.get(prefix + 'operational', 'ACTIVE')).upper()
        if op_state not in ALLOWED_OPERATIONAL:
            op_state = 'FAULT_PAUSED'
        op_blocked = (op_state != 'ACTIVE')

        ledger_tr = str(props.get(prefix + 'transition', 'NONE')).strip().upper()
        if ledger_tr not in ALLOWED_TRANSITIONS:
            ledger_tr = 'INVALID'
        rt = rt_transitions.get(rid_str, {})
        rt_tr = rt.get('transition', 'INVALID') if verification_states is None else 'NONE'
        effective_tr = ledger_tr if ledger_tr != 'NONE' else rt_tr
        transition_active = (effective_tr != 'NONE')

        vs_name, verified_ready = _resolve_verification_fail_closed(effective_vs, rt_status, rid_str)
        if verification_states is None and verified_ready:
            # Runtime is only trusted when its complete state matches the snapshot ledger.
            expected_paused = op_blocked or global_paused or transition_active
            if not (rt.get('valid') is True and rt.get('state') == state
                    and rt.get('operational') == op_state and rt.get('transition') == ledger_tr
                    and rt.get('global_paused') is global_paused and rt.get('paused') is expected_paused
                    and prefix+'state' in props and prefix+'operational' in props and prefix+'transition' in props
                    and 'global.paused' in props):
                vs_name, verified_ready = 'UNVERIFIED_STARTUP', False
        paused = op_blocked or global_paused or (not verified_ready) or transition_active

        if state != 'UNDISCOVERED':
            discovered += 1
        if state == 'RESTORED':
            restored += 1

        hide = bool(rdef.get('hide_until_discovered', True))
        if state == 'UNDISCOVERED' and hide:
            hidden_idx += 1
            out.append({
                'id': f'undiscovered_{hidden_idx}',
                'title': '未知失联区域',
                'state': 'undiscovered',
                'paused': paused,
                'verified': verified_ready,
                'verification_state': vs_name.lower(),
                'transition': 'none',
                'coords': None,
                'summary': '尚未探明，等待幸存者深入探索发现。',
                'stage_goals': [],
            })
            continue

        prereq = rdef.get('prerequisites') or {}
        center = (rdef.get('bounds') or {}).get('center')
        coords = list(center[:3]) if state != 'UNDISCOVERED' and isinstance(center, list) and len(center) == 3 else None
        summary_map = rdef.get('summary') or {}
        summary = str(summary_map.get(state, ''))

        stage_goals = []
        stage_key = 'investigating' if state == 'INVESTIGATING' else 'repairing' if state == 'REPAIRING' else None
        if stage_key:
            stage_def = (rdef.get('stages') or {}).get(stage_key) or {}
            stage_min_era = _safe_int((stage_def.get('prerequisites') or {}).get('min_era', 0), 0)
            if world_era_zero_based >= stage_min_era:
                for gkey, gdef in (stage_def.get('goals') or {}).items():
                    if not isinstance(gdef, dict):
                        continue
                    kind = str(gdef.get('kind', ''))
                    target = _safe_int(gdef.get('target', 1), 1)
                    gobj = {
                        'id': str(gkey),
                        'title': str(gdef.get('title', '')),
                        'kind': kind,
                        'count': _safe_int(props.get(f'{prefix}count.{gkey}', '0'), 0),
                        'target': target,
                    }
                    if kind == 'sfplace':
                        gobj['ready_count'] = _count_active_machines(props, prefix, str(gkey), gdef, target)
                    if state != 'UNDISCOVERED' and (gobj['count']<target or gobj.get('ready_count',target)<target):
                        locations=[]
                        if kind=='visit':
                            parts=str(gdef.get('arg','')).split(',')
                            if len(parts)==4 and all(re.fullmatch(r'-?\d+',x.strip()) for x in parts):locations.append([int(x) for x in parts[:3]])
                        elif kind=='sfplace':
                            locations=gdef.get('install_slots') or []
                        locations=[v for v in locations if isinstance(v,list) and len(v)==3 and all(type(x) is int for x in v) and -64<=v[1]<=320]
                        if locations:gobj['coords']=locations[:16]
                    stage_goals.append(gobj)

        repairing = ((rdef.get('stages') or {}).get('repairing') or {})
        repair_era = _safe_int((repairing.get('prerequisites') or {}).get('min_era',0),0)
        waiting_era = (state == 'INVESTIGATING' and bool(stage_goals) and
                       all(g['count']>=g['target'] and g.get('ready_count',g['target'])>=g['target'] for g in stage_goals)
                       and world_era_zero_based < repair_era)
        item = {
            'waiting_next_era': repair_era+1 if waiting_era else None,
            'business_paused': op_blocked or global_paused or transition_active,
            'id': rid_str,
            'title': str(rdef.get('title', rid_str)),
            'state': state.lower(),
            'paused': paused,
            'verified': verified_ready,
            'verification_state': vs_name.lower(),
            'transition': effective_tr.lower(),
            'min_era': _safe_int(prereq.get('min_era', 0), 0) + 1,
            'coords': coords,
            'summary': summary,
            'stage_goals': stage_goals,
        }
        if state == 'RESTORED':
            features_active = verified_ready and (not op_blocked) and (not global_paused) and (not transition_active)
            item['restored_features_active'] = features_active
            feats = []
            if features_active:
                rf = rdef.get('restored_features') or {}
                if rf.get('safe_zone_suppress_normal_spawns'):
                    feats.append('safe_zone')
                if (rf.get('daily_supply') or {}).get('enabled'):
                    feats.append('daily_supply')
                if (rf.get('airdrop_landing_pad') or {}).get('enabled'):
                    feats.append('airdrop_pad')
            item['restored_features'] = feats
        out.append(item)

    return {
        'regions_state': 'ok',
        'regions_fresh': regions_fresh,
        'runtime_status': rt_status,
        'regions_summary': {
            'total': total_public,
            'discovered': discovered,
            'restored': restored,
        },
        'regions': out,
    }


def region_projection(wp_dir, world_era_zero_based, verification_states=None, now_epoch_sec=None, max_age_seconds=DEFAULT_MAX_AGE_SECONDS):
    try:
        return _region_projection(wp_dir, world_era_zero_based, verification_states, now_epoch_sec, max_age_seconds)
    except (OSError, ValueError, TypeError, AttributeError, OverflowError, KeyError):
        return {'regions_state':'unavailable','regions_fresh':False,'runtime_status':'invalid','regions':[]}

def _selftest():
    import tempfile
    now = 1_800_000_100
    with tempfile.TemporaryDirectory() as td:
        d = Path(td)
        # 1. missing files -> disabled
        assert region_projection(d, 0, now_epoch_sec=now)['regions_state'] == 'disabled'

        # 2. enabled=false -> disabled
        (d / 'regions.yml').write_text(
            'schema: 1\nenabled: false\nworld: wasteland\nregions: {}\n', encoding='utf-8'
        )
        assert region_projection(d, 0, now_epoch_sec=now)['regions_state'] == 'disabled'

        # 3. enabled=true, missing ledger -> unavailable
        cfg = (
            'schema: 1\nenabled: true\nworld: wasteland\nregions:\n'
            '  old_signal_station:\n'
            '    title: "旧信号站"\n    public: true\n    hide_until_discovered: true\n'
            '    bounds: {center: [36, 72, 36]}\n'
            '    summary:\n      UNDISCOVERED: "机密"\n      REPAIRING: "抢修中"\n      RESTORED: "已恢复"\n'
            '    stages:\n      repairing:\n        prerequisites: {min_era: 1}\n'
            '        goals:\n          cv_s2_power:\n            title: "指定槽位安装发电机"\n            kind: sfplace\n            target: 1\n            install_slots:\n              - [39, 72, 36]\n'
            '    restored_features:\n      safe_zone_suppress_normal_spawns: true\n'
            '      daily_supply: {enabled: true}\n'
            '    managed_anchors: {secret_a: {pos: [1,2,3]}}\n'
        )
        (d / 'regions.yml').write_text(cfg, encoding='utf-8')
        assert region_projection(d, 1, now_epoch_sec=now)['regions_state'] == 'unavailable'

        # 4. RESTORED + ACTIVE + NO runtime export file -> MUST FAIL CLOSED (NEVER default VERIFIED!)
        (d / 'regions-v1.properties').write_text(
            'schema=1\nglobal.paused=false\n'
            'region.old_signal_station.state=RESTORED\n'
            'region.old_signal_station.operational=ACTIVE\n'
            'region.old_signal_station.transition=NONE\n',
            encoding='iso-8859-1',
        )
        p_no_rt = region_projection(d, 1, now_epoch_sec=now)
        r_no_rt = p_no_rt['regions'][0]
        assert p_no_rt['regions_fresh'] is False and p_no_rt['runtime_status'] == 'missing'
        assert r_no_rt['paused'] is True and r_no_rt['verified'] is False
        assert r_no_rt['verification_state'] == 'unverified_startup'
        assert r_no_rt['restored_features_active'] is False and r_no_rt['restored_features'] == []

        # 5. STALE runtime export (age=151 > 150) -> MUST FAIL CLOSED!
        (d / 'regions-public-status.json').write_text(json.dumps({
            'schema': 1, 'max_age_seconds': 150, 'checked_at': now - 151, 'regions_state': 'ok', 'global_paused': False,
            'regions': [{'id': 'old_signal_station', 'state':'restored','operational':'active','paused':False,'verified': True, 'verification_state': 'verified', 'transition': 'none'}],
        }), encoding='utf-8')
        p_stale = region_projection(d, 1, now_epoch_sec=now)
        r_stale = p_stale['regions'][0]
        assert p_stale['regions_fresh'] is False and p_stale['runtime_status'] == 'stale'
        assert r_stale['paused'] is True and r_stale['verified'] is False
        assert r_stale['verification_state'] == 'stale'
        assert r_stale['restored_features_active'] is False and r_stale['restored_features'] == []

        # 6. Future clock-skewed & corrupt & wrong-schema runtime export -> FAIL CLOSED!
        (d / 'regions-public-status.json').write_text(json.dumps({
            'schema': 1, 'max_age_seconds': 150, 'checked_at': now + 120, 'regions_state': 'ok', 'global_paused':False, 'regions': [],
        }), encoding='utf-8')
        assert region_projection(d, 1, now_epoch_sec=now)['runtime_status'] == 'stale'
        (d / 'regions-public-status.json').write_text('{bad-json', encoding='utf-8')
        assert region_projection(d, 1, now_epoch_sec=now)['runtime_status'] == 'invalid'
        (d / 'regions-public-status.json').write_text(json.dumps({
            'schema': 99, 'checked_at': now, 'regions_state': 'ok', 'regions': [],
        }), encoding='utf-8')
        assert region_projection(d, 1, now_epoch_sec=now)['runtime_status'] == 'invalid'

        # 7. FRESH valid runtime export + RESTORED + ACTIVE + NONE -> active!
        (d / 'regions-public-status.json').write_text(json.dumps({
            'schema': 1, 'max_age_seconds': 150, 'checked_at': now - 20, 'regions_state': 'ok', 'global_paused': False,
            'regions': [{'id': 'old_signal_station', 'state':'restored','operational':'active','paused':False,'verified': True, 'verification_state': 'verified', 'transition': 'none'}],
        }), encoding='utf-8')
        p_ok = region_projection(d, 1, now_epoch_sec=now)
        r_ok = p_ok['regions'][0]
        assert p_ok['regions_fresh'] is True and p_ok['runtime_status'] == 'ok'
        assert r_ok['paused'] is False and r_ok['verified'] is True and r_ok['transition'] == 'none'
        assert r_ok['restored_features_active'] is True and r_ok['restored_features'] == ['safe_zone', 'daily_supply']
        assert 'features' not in r_ok

        # 8. RESTORED + ACTIVE + VERIFIED + transition=APPLYING (and REQUESTED) -> MUST FAIL CLOSED!
        for tr_val in ('APPLYING', 'REQUESTED'):
            (d / 'regions-v1.properties').write_text(
                f'schema=1\nglobal.paused=false\n'
                f'region.old_signal_station.state=RESTORED\n'
                f'region.old_signal_station.operational=ACTIVE\n'
                f'region.old_signal_station.transition={tr_val}\n',
                encoding='iso-8859-1',
            )
            p_tr = region_projection(d, 1, now_epoch_sec=now)
            r_tr = p_tr['regions'][0]
            assert r_tr['paused'] is True and r_tr['transition'] == tr_val.lower()
            assert r_tr['restored_features_active'] is False and r_tr['restored_features'] == []

        # 9. Runtime says APPLYING while ledger still NONE -> cross-check fails closed!
        (d / 'regions-v1.properties').write_text(
            'schema=1\nglobal.paused=false\n'
            'region.old_signal_station.state=RESTORED\n'
            'region.old_signal_station.operational=ACTIVE\n'
            'region.old_signal_station.transition=NONE\n',
            encoding='iso-8859-1',
        )
        (d / 'regions-public-status.json').write_text(json.dumps({
            'schema': 1, 'max_age_seconds': 150, 'checked_at': now - 5, 'regions_state': 'ok', 'global_paused':False,
            'regions': [{'id': 'old_signal_station', 'state':'restored','operational':'active','paused':True,'verified': True, 'verification_state': 'verified', 'transition': 'applying'}],
        }), encoding='utf-8')
        p_rt_app = region_projection(d, 1, now_epoch_sec=now)
        assert p_rt_app['regions'][0]['paused'] is True and p_rt_app['regions'][0]['restored_features_active'] is False

        # 10. UNDISCOVERED privacy + global.paused + no transition leak
        (d / 'regions-v1.properties').write_text(
            'schema=1\nglobal.paused=true\n'
            'region.old_signal_station.state=UNDISCOVERED\n'
            'region.old_signal_station.operational=ACTIVE\n'
            'region.old_signal_station.transition=REQUESTED\n'
            'region.old_signal_station.name.abc=SecretPlayer\n'
            'region.old_signal_station.contrib.cv_s2_power.abc=25\n',
            encoding='iso-8859-1',
        )
        p_hid = region_projection(d, 0, verification_states={'old_signal_station': 'VERIFIED'}, now_epoch_sec=now)
        blob = json.dumps(p_hid, ensure_ascii=False)
        r_hid = p_hid['regions'][0]
        assert r_hid['id'] == 'undiscovered_1' and r_hid['paused'] is True and r_hid['transition'] == 'none'
        for forbidden in ('old_signal_station', '旧信号站', '36', 'SecretPlayer', 'managed_anchors', 'cv_s2_power', 'requested'):
            assert forbidden not in blob, f'LEAK: {forbidden}'

        # 11. REPAIRING machine.<gkey>.<coord>=ACTIVE filtering + FAULT_PAUSED
        (d / 'regions-v1.properties').write_text(
            'schema=1\nglobal.paused=false\n'
            'region.old_signal_station.state=REPAIRING\n'
            'region.old_signal_station.operational=FAULT_PAUSED\n'
            'region.old_signal_station.transition=NONE\n'
            'region.old_signal_station.count.cv_s2_power=1\n'
            'region.old_signal_station.machine.cv_s2_power.99_72_99=ACTIVE:SOLAR_GENERATOR\n',
            encoding='iso-8859-1',
        )
        r_off = region_projection(d, 1, verification_states={'old_signal_station': 'VERIFIED'}, now_epoch_sec=now)['regions'][0]
        assert r_off['paused'] is True and r_off['stage_goals'][0]['ready_count'] == 0

        (d / 'regions-v1.properties').write_text(
            'schema=1\nglobal.paused=false\n'
            'region.old_signal_station.state=REPAIRING\n'
            'region.old_signal_station.operational=ACTIVE\n'
            'region.old_signal_station.transition=NONE\n'
            'region.old_signal_station.count.cv_s2_power=1\n'
            'region.old_signal_station.machine.cv_s2_power.39_72_36=ACTIVE:SOLAR_GENERATOR\n'
            'region.old_signal_station.machine.cv_s2_power.40_72_36=BROKEN:COAL_GENERATOR\n',
            encoding='iso-8859-1',
        )
        r_rep = region_projection(d, 1, verification_states={'old_signal_station': 'VERIFIED'}, now_epoch_sec=now)['regions'][0]
        assert r_rep['paused'] is False and r_rep['stage_goals'][0]['ready_count'] == 1

        # 12. WAITING_UNLOADED & missing key in explicit verification_states -> fail-closed
        (d / 'regions-v1.properties').write_text(
            'schema=1\nglobal.paused=false\n'
            'region.old_signal_station.state=RESTORED\n'
            'region.old_signal_station.operational=ACTIVE\n'
            'region.old_signal_station.transition=NONE\n',
            encoding='iso-8859-1',
        )
        r_miss = region_projection(d, 1, verification_states={}, now_epoch_sec=now)['regions'][0]
        assert r_miss['paused'] is True and r_miss['verified'] is False and r_miss['restored_features_active'] is False
        r_wait = region_projection(d, 1, verification_states={'old_signal_station': 'WAITING_UNLOADED'}, now_epoch_sec=now)['regions'][0]
        assert r_wait['paused'] is True and r_wait['verification_state'] == 'waiting_unloaded' and r_wait['restored_features'] == []

    print('region_public_reader self-test: 12/12 cases passed (fail-closed runtime freshness + APPLYING + zero leak)')


if __name__ == '__main__':
    import sys
    if '--self-test' in sys.argv:
        _selftest()
