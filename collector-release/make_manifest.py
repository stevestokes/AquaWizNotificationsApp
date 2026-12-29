"""Generate or increment a component's release manifest after review/testing.

Run from collector-release/:
  python3 make_manifest.py fusion 2 1.0.1
Apex accepts collector.py; Fusion requires the four known modules.
Do not commit site config, passwords, tokens, SQLite or session files.
"""
import hashlib,json,sys
from pathlib import Path
HERE=Path(__file__).resolve().parent
FILES={'apex':{'collector.py'},'fusion':{'manual_sync.py','adapter.py','fusion.py','transport.py'}}
if __name__=='__main__':
    group,generation,version=sys.argv[1:]
    assert group in FILES
    path=HERE/'manifest.json'
    manifest=json.loads(path.read_text()) if path.exists() else {'format':1,'components':{k:None for k in FILES}}
    previous=manifest['components'][group]
    assert int(generation) > (previous['generation'] if previous else 0)
    manifest['components'][group]={'generation':int(generation),'version':version,'sha256':{
        f:hashlib.sha256((HERE/group/f).read_bytes()).hexdigest() for f in sorted(FILES[group])}}
    path.write_text(json.dumps(manifest,indent=2,sort_keys=True)+'\n')
