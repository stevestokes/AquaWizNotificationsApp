"""Standard-library offline tests. No real credentials, controller or database."""
import base64
import contextlib
import importlib.util
import json
import os
from pathlib import Path
import shutil
import tempfile
import unittest
from unittest.mock import patch

HERE=Path(__file__).resolve().parent
def load(path, name):
    spec=importlib.util.spec_from_file_location(name,path)
    module=importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module

class UpdaterTests(unittest.TestCase):
    def setUp(self):
        self.temp=tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root=Path(self.temp.name)
        shutil.copy(HERE/'collector_updater.py',self.root/'collector_updater.py')
        self.u=load(self.root/'collector_updater.py','updater_fixture')
        self.u.STORE.mkdir()
        self.local="from pathlib import Path\ndef main():\n Path('runs').open('a').write('local\\n')\n"
        (self.root/'collector.py').write_text(self.local)
        (self.root/'manual_sync.py').write_text(self.local)
        (self.root/'settings.json').write_text('fixture-only')
        (self.root/'reef.sqlite').write_bytes(b'fixture-only')
        self.s=self.u.load_state()
    def release(self,name,gen,body):
        code={f:(body if f in ('collector.py','manual_sync.py') else b'') for f in self.u.FILES[name]}
        return {'generation':gen,'version':f'v{gen}','sha256':{f:self.u.digest(v) for f,v in code.items()}},code
    def stage(self,name,gen,body):
        release,code=self.release(name,gen,body)
        self.u.stage(self.s,name,release,lambda n,f:code[f])
        return release,code
    def test_round_trip_and_failed_candidate(self):
        self.stage('fusion',1,b"from pathlib import Path\ndef main():\n Path('runs').open('a').write('remote1\\n')\n")
        self.assertTrue(self.u.run_component(self.s,'apex'))
        self.assertTrue(self.u.run_component(self.s,'fusion'))
        self.assertEqual(self.s['components']['fusion']['active']['version'],'v1')
        self.stage('fusion',2,b"def main():\n raise RuntimeError()\n")
        self.assertTrue(self.u.run_component(self.s,'fusion'))
        group=self.s['components']['fusion']
        self.assertEqual((group['active']['version'],group['status'],group['rejected']),('v1','rolled_back','v2'))
        self.assertEqual((self.root/'runs').read_text(),'local\nremote1\nremote1\n')
        self.assertEqual((self.root/'settings.json').read_text(),'fixture-only')
        self.assertEqual((self.root/'reef.sqlite').read_bytes(),b'fixture-only')
    def test_bad_checksum_syntax_and_downgrade(self):
        release,code=self.release('fusion',1,b'def main(): pass\n')
        with self.assertRaises(ValueError):self.u.stage(self.s,'fusion',release,lambda n,f:b'wrong')
        self.assertEqual(self.s['components']['fusion']['highest'],0)
        bad,c=self.release('fusion',1,b'def invalid(')
        with self.assertRaises(SyntaxError):self.u.stage(self.s,'fusion',bad,lambda n,f:c[f])
        self.stage('fusion',2,b'def main(): pass\n')
        self.u.stage(self.s,'fusion',release,lambda n,f:code[f])
        self.assertEqual(self.s['components']['fusion']['candidate']['generation'],2)
    def test_offline_is_nonfatal(self):
        with patch.object(self.u,'fetch',side_effect=OSError):
            self.u.check_remote(self.s)
        self.assertEqual(self.s['remote_status'],'OSError')
        self.assertTrue(self.u.run_component(self.s,'apex'))
        self.assertTrue(self.u.run_component(self.s,'fusion'))
    def test_pinned_commit_and_independent_components(self):
        f,fc=self.release('fusion',1,b'def main(): pass\n')
        a,ac=self.release('apex',1,b'def main(): pass\n')
        obj={'format':1,'components':{'apex':a,'fusion':f}}
        fake_sha='a'*40
        base=self.u.RAW+fake_sha+'/collector-release/'
        responses={self.u.REF_URL:json.dumps({'ref':'refs/heads/collector-stable','object':{'type':'commit','sha':fake_sha}}).encode(),
                   base+'manifest.json':json.dumps(obj).encode(),
                   **{base+'fusion/'+k:v for k,v in fc.items()},
                   **{base+'apex/'+k:b'bad hash' for k in ac}}
        with patch.object(self.u,'fetch',side_effect=lambda url,limit=0:responses[url]):
            self.u.check_remote(self.s)
        self.assertEqual(self.s['components']['apex']['download_error'],'ValueError')
        self.assertEqual(self.s['components']['fusion']['candidate']['version'],'v1')
        self.assertTrue(self.u.run_component(self.s,'apex'))
        self.assertTrue(self.u.run_component(self.s,'fusion'))
    def test_manifest_attacks(self):
        release,_=self.release('fusion',1,b'def main(): pass\n')
        release['sha256']['../settings.json']='a'*64
        with self.assertRaises(ValueError):self.u.validate_manifest(json.dumps({'format':1,'components':{'apex':None,'fusion':release}}))
    def test_active_failure_rolls_back(self):
        self.stage('fusion',1,b'def main(): pass\n')
        self.assertTrue(self.u.run_component(self.s,'fusion'))
        with patch.object(self.u,'launch',side_effect=[False,False,True]):
            self.assertFalse(self.u.run_component(self.s,'fusion'))
            self.assertTrue(self.u.run_component(self.s,'fusion'))
        self.assertIsNone(self.s['components']['fusion']['active'])
        self.assertEqual(self.s['components']['fusion']['status'],'rolled_back')

class FusionTests(unittest.TestCase):
    def test_local_anchor_mapping_and_exact_ids(self):
        import datetime as dt
        from unittest.mock import patch
        module=load(HERE/'fusion'/'fusion.py','fusion_fixture')
        with tempfile.TemporaryDirectory() as temp:
            old=Path.cwd()
            try:
                os.chdir(temp)
                names=['Alk','Ca','Mg','NO3','PO4']
                codes=[1,2,3,5,6]
                raw=[]
                expected={}
                for i,(name,code) in enumerate(zip(names,codes)):
                    moment=dt.datetime(2026,12,1,18,i,tzinfo=dt.timezone.utc)
                    ms=int(round(module.eastern(moment).replace(tzinfo=dt.timezone.utc).timestamp()*1000))
                    expected[name]=[ms,i+1]
                    raw.append({'_id':f'{i+1:024x}','type':code,'date':moment.isoformat(),'value':i+1})
                Path('collector-site.json').write_text(json.dumps({'controller_id':'a'*24,'serial':'AC5:9876','expected':expected}))
                rows,mapping=module.parse_log(raw)
                self.assertEqual(len(rows),5)
                self.assertEqual(mapping[3],'Mg')
                self.assertTrue(all(r['result_id']=='9876:'+str(expected[r['analyte']][0]) for r in rows))
                with self.assertRaises(ValueError):module.parse_log(raw[:4])
            finally:os.chdir(old)

if __name__=='__main__':unittest.main()
