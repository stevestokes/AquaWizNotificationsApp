"""HTTPS session for a single Apex Fusion account. No browser or external packages."""
import json, os, tempfile
from urllib.request import build_opener,Request,ProxyHandler,HTTPCookieProcessor,HTTPRedirectHandler
from urllib.error import HTTPError
from http.cookiejar import MozillaCookieJar
from pathlib import Path
import re
HOST='https://apexfusion.com'
class Direct(HTTPRedirectHandler):
    def redirect_request(self,*args,**kwargs):return None
class AuthRequired(Exception):pass
class Session:
    def __init__(self,path):
        self.path=Path(path)
        self.jar=MozillaCookieJar(str(path))
        if self.path.exists():
            self.jar.load(ignore_discard=True)
        self.opener=build_opener(ProxyHandler({}),Direct(),HTTPCookieProcessor(self.jar))
    def save(self):
        fd,fn=tempfile.mkstemp(dir=self.path.parent)
        os.close(fd)
        try:
            self.jar.save(fn,ignore_discard=True)
            os.replace(fn,self.path)
        finally:Path(fn).unlink(missing_ok=True)
    def read(self,path,body=None,mime=None,headers=None):
        if not re.fullmatch(r'/(?!/)[a-zA-Z0-9_?&=/.:%+-]+',path) or '..' in path:raise ValueError('invalid path')
        h={'Accept':'application/json','User-Agent':'AquaWiz-Synology/1.0','Referer':HOST+'/'}
        if body is not None:h.update({'Origin':HOST,'Content-Type':mime})
        if headers:h.update(headers)
        req=Request(HOST+path,data=body,headers=h)
        try:
            with self.opener.open(req,timeout=8) as r:
                if r.geturl()!=HOST+path:raise ValueError('unexpected destination')
                if r.headers.get('Content-Encoding','').lower()=='gzip':
                    import gzip
                    with gzip.GzipFile(fileobj=r) as stream: data=stream.read(8000001)
                else: data=r.read(8000001)
                if len(data)>8000000:raise ValueError('oversized response')
                if r.headers.get_content_type()=='text/html':raise AuthRequired()
                return json.loads(data) if data.strip() else None
        except HTTPError as ex:
            if ex.code in (301,302,303,307,308) and body is None and ex.headers.get('Location','').split('?')[0] in ('/','/login',HOST+'/',HOST+'/login'): raise AuthRequired() from None
            if ex.code in (401,403):raise AuthRequired() from None
            raise
