#!/usr/bin/env python3
"""Local AquaWiz launcher/updater. Python 3.9+, standard library only.

Only the dedicated owner-controlled GitHub collector-stable ref is trusted.
Fetch the immutable commit, validate manifest and file hashes, then trial each
component independently. Configuration, DB, sessions and launcher stay local.
"""
import argparse
import fcntl
import hashlib
import importlib
import json
import logging
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import time
from urllib.request import Request, build_opener, ProxyHandler, HTTPRedirectHandler

ROOT = Path(__file__).resolve().parent
STORE = ROOT / '.collector-updates'
STATE = STORE / 'state.json'
REPO = 'stevestokes/AquaWizNotificationsApp'
REF = 'collector-stable'
REF_URL = 'https://api.github.com/repos/' + REPO + '/git/refs/heads/' + REF
RAW = 'https://raw.githubusercontent.com/' + REPO + '/'
CHECK_EVERY = 900
FILES = {'apex': {'collector.py'}, 'fusion': {'manual_sync.py', 'adapter.py', 'fusion.py', 'transport.py'}}
LIMIT = 262144
TIMEOUT = 180

class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, *args, **kwargs):
        return None

def fetch(url, limit=LIMIT):
    if url != REF_URL and not url.startswith(RAW):
        raise ValueError('untrusted origin')
    req = Request(url, headers={'User-Agent': 'AquaWiz-Collector-Updater/1.0',
                                'Accept': 'application/vnd.github+json' if url == REF_URL else '*/*'})
    with build_opener(ProxyHandler({}), NoRedirect()).open(req, timeout=5) as reply:
        if reply.geturl() != url:
            raise ValueError('redirect')
        data = reply.read(limit + 1)
        if len(data) > limit:
            raise ValueError('oversized response')
        return data

def digest(data):
    return hashlib.sha256(data).hexdigest()

def atomic_json(path, value):
    fd, tmp = tempfile.mkstemp(prefix='.tmp-', dir=path.parent)
    try:
        with os.fdopen(fd, 'w', encoding='utf-8') as stream:
            json.dump(value, stream, sort_keys=True, indent=2)
            stream.write('\n')
            stream.flush()
            os.fsync(stream.fileno())
        os.replace(tmp, path)
    finally:
        Path(tmp).unlink(missing_ok=True)

def load_state():
    if STATE.exists():
        state = json.loads(STATE.read_text())
        if state.get('format') != 1 or set(state.get('components',{})) != set(FILES) or not all(isinstance(g,dict) and {'active','candidate','previous','highest','status'} <= set(g) for g in state['components'].values()):
            raise ValueError('state format')
        return state
    return {'format': 1, 'next_check': 0, 'components': {
        name: {'active': None, 'candidate': None, 'previous': None, 'highest': 0,
               'status': 'local'} for name in FILES}}

def save(state):
    atomic_json(STATE, state)

def validate_manifest(data):
    obj = json.loads(data)
    if obj.get('format') != 1 or not isinstance(obj.get('components'), dict):
        raise ValueError('manifest format')
    if set(obj['components']) != set(FILES):
        raise ValueError('manifest components')
    for name, release in obj['components'].items():
        if release is None:
            continue
        if not isinstance(release, dict) or set(release) != {'generation','version','sha256'}:
            raise ValueError('release shape')
        if type(release['generation']) is not int or not 1 <= release['generation'] <= 1000000:
            raise ValueError('generation')
        if not isinstance(release['version'], str) or not re.fullmatch(r'[A-Za-z0-9][A-Za-z0-9_.-]{0,63}', release['version']):
            raise ValueError('version')
        if not isinstance(release['sha256'], dict) or set(release['sha256']) != FILES[name]:
            raise ValueError('file list')
        if not all(isinstance(v,str) and re.fullmatch(r'[a-f0-9]{64}',v) for v in release['sha256'].values()):
            raise ValueError('digest')
    return obj

def release_dir(name, item):
    if not re.fullmatch(r'[0-9]+-[a-f0-9]{64}', item['key']):
        raise ValueError('release key')
    return STORE / name / item['key']

def version(item):
    return item['version'] if item else 'local'

def verify_dir(name, item):
    folder = release_dir(name, item)
    if folder.is_symlink() or not folder.is_dir():
        raise ValueError('release directory')
    for filename, sha in item['sha256'].items():
        p = folder / filename
        if p.is_symlink() or not p.is_file() or digest(p.read_bytes()) != sha:
            raise ValueError('release integrity')
    return folder

def stage(state, name, release, get_file):
    if release is None:
        return
    group = state['components'][name]
    gen = release['generation']
    if gen <= group['highest']:
        return
    # Stage all files before advancing the durable generation or pointer.
    key = str(gen) + '-' + digest(json.dumps(release, sort_keys=True).encode())
    item = dict(release, key=key)
    parent = STORE / name
    parent.mkdir(mode=0o700, exist_ok=True)
    final = release_dir(name, item)
    if final.exists():
        verify_dir(name, item)
    else:
        with tempfile.TemporaryDirectory(prefix='.stage-', dir=parent) as tmp:
            for fname, sha in release['sha256'].items():
                data = get_file(name, fname)
                if not isinstance(data, bytes) or len(data) > LIMIT or digest(data) != sha:
                    raise ValueError('checksum mismatch')
                # Syntax-check every module; don't execute during staging.
                compile(data, fname, 'exec')
                (Path(tmp) / fname).write_bytes(data)
            os.rename(tmp, final)
    group.update(candidate=item, highest=gen, status='staged')
    save(state)

def stage_seed(state):
    # The private installer includes a known initial release for offline install.
    import base64
    p = ROOT / 'collector_seed.json'
    if not p.is_file() or p.is_symlink():
        return
    raw = p.read_bytes()
    if len(raw) > 4 * LIMIT:
        raise ValueError('seed size')
    seed = json.loads(raw)
    manifest = validate_manifest(json.dumps(seed['manifest']))
    for name, release in manifest['components'].items():
        stage(state, name, release, lambda n,f: base64.b64decode(seed['files'][n][f], validate=True))

def check_remote(state):
    if time.time() < state['next_check']:
        return
    state['next_check'] = time.time() + CHECK_EVERY
    save(state)
    try:
        ref = json.loads(fetch(REF_URL, 65536))
        sha = ref['object']['sha']
        if ref['ref'] != 'refs/heads/' + REF or ref['object']['type'] != 'commit' or not re.fullmatch(r'[a-f0-9]{40}',sha):
            raise ValueError('unexpected ref')
        base = RAW + sha + '/collector-release/'
        manifest = validate_manifest(fetch(base + 'manifest.json', 65536))
        for name, release in manifest['components'].items():
            try:
                stage(state, name, release, lambda n,f: fetch(base + n + '/' + f))
            except Exception as error:
                state['components'][name]['download_error'] = type(error).__name__
                save(state)
            else:
                state['components'][name].pop('download_error', None)
        state.update(last_check=time.time(), remote_commit=sha, remote_status='ok')
    except Exception as error:
        state['remote_status'] = type(error).__name__
    save(state)

class Status(logging.Handler):
    failed = False
    def emit(self, record):
        self.failed = True

def worker(name, location, apex_location, release_version, apex_version):
    # Worker executes in the original directory, regardless of code location.
    # Local collector module is shared with the Fusion reader, staging never
    # copies or replaces the credentials or SQLite database.
    os.chdir(ROOT)
    root = str(ROOT)
    paths = [apex_location, location, root] if name == "fusion" and location == root else [location, apex_location, root]
    sys.path[:] = list(dict.fromkeys(paths + sys.path))
    os.environ['AW_COLLECTOR_VERSION'] = release_version
    os.environ['AW_APEX_VERSION'] = apex_version
    status = Status(logging.ERROR)
    logger = logging.getLogger()
    logger.handlers[:] = [status]
    logger.setLevel(logging.ERROR)
    try:
        module = importlib.import_module('collector' if name == 'apex' else 'manual_sync')
        module.RotatingFileHandler = lambda *args, **kwargs: logging.NullHandler()
        module.main()
    except SystemExit as exc:
        if exc.code:
            return 1
    except Exception:
        return 1
    # Fusion sign-in and vendor errors are distinct health states. They do not
    # constitute a failed software process; keep their diagnostic health row.
    return int(name == 'apex' and status.failed)

def launch(state, name, item):
    group = state['components'][name]
    apex = item if name == 'apex' else state['components']['apex']['active']
    try:
        folder = verify_dir(name, item) if item else ROOT
        apex_folder = verify_dir('apex', apex) if apex else ROOT
        if name == 'fusion' and not (folder / 'manual_sync.py').is_file():
            return item is None  # original collector may not have Fusion yet
        result = subprocess.run([sys.executable, '-B', str(Path(__file__).resolve()),
            '--worker', name, str(folder), str(apex_folder), version(item), version(apex)],
            cwd=ROOT, stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL, timeout=TIMEOUT, check=False)
        group['last_exit'] = result.returncode
        return result.returncode == 0
    except Exception as error:
        group['last_exit'] = type(error).__name__
        return False

def run_component(state, name):
    group = state['components'][name]
    candidate = group['candidate']
    if candidate:
        if launch(state, name, candidate):
            group.update(previous=group['active'], active=candidate, candidate=None,
                         status='active', last_success=time.time(), failures=0)
            save(state)
            return True
        group.update(candidate=None, status='rolled_back', rejected=version(candidate),
                     rejected_exit=group.get('last_exit'), rollback_at=time.time())
        save(state)
    ok = launch(state, name, group['active'])
    # An already activated broken release also falls back after two failures.
    if ok:
        group.update(last_success=time.time(), failures=0)
    else:
        group['failures'] = group.get('failures', 0) + 1
        if group['active'] and group['failures'] >= 2:
            rejected = group['active']
            group.update(active=group['previous'], previous=None, failures=0,
                         status='rolled_back', rejected=version(rejected), rejected_exit=group.get('last_exit'), rollback_at=time.time())
            save(state)
            ok = launch(state, name, group['active'])
            if ok:
                group['last_success'] = time.time()
    save(state)
    return ok

def main():
    os.umask(0o077)
    os.chdir(ROOT)
    if len(sys.argv) > 1 and sys.argv[1] == '--worker':
        if len(sys.argv) != 7 or sys.argv[2] not in FILES:
            return 2
        return worker(*sys.argv[2:])
    STORE.mkdir(mode=0o700, exist_ok=True)
    if STORE.is_symlink():
        return 3
    os.chmod(STORE,0o700)
    with (STORE / 'lock').open('a') as lock:
        try:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            return 0
        try:
            state = load_state()
        except Exception:
            # Do not erase a damaged update state; original local code can
            # continue without remote activation until manually investigated.
            for name in FILES:
                worker_args = [sys.executable,'-B',str(Path(__file__).resolve()),'--worker',name,str(ROOT),str(ROOT),'local','local']
                subprocess.run(worker_args,cwd=ROOT,stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL,timeout=TIMEOUT)
            return 3
        if '--status' in sys.argv:
            print(json.dumps({
                'remote_status':state.get('remote_status','not checked'),
                'remote_commit':state.get('remote_commit'),
                'components':{n:{'active':version(g['active']),'pending':version(g['candidate']) if g['candidate'] else None,
                                  'status':g['status'],'last_exit':g.get('last_exit'),'last_success':g.get('last_success'),
                                  'rejected':g.get('rejected'),'download_error':g.get('download_error')}
                              for n,g in state['components'].items()}}, indent=2))
            return 0
        try:
            stage_seed(state)
        except Exception as error:
            state['seed_error'] = type(error).__name__
            save(state)
        # Never postpone sensor collection to download release metadata.
        apex = run_component(state, 'apex')
        fusion = run_component(state, 'fusion')
        check_remote(state)
        return (0 if apex else 1) | (0 if fusion else 2)

if __name__ == '__main__':
    sys.exit(main())
