"""Read-only Fusion measurements with a private, persistent session."""
import json,logging,os
from transport import Session as BaseSession,AuthRequired,HTTPError,HOST
from urllib.request import Request

def diagnostic(stage,err):
    import gzip,io
    data=b''
    try:
        data=err.read(65536)
        if err.headers.get('Content-Encoding','').lower()=='gzip':
            data=gzip.GzipFile(fileobj=io.BytesIO(data)).read(65536)
        data=data.lower()
    except Exception:
        data=b''
    tags=[]
    if err.headers.get('cf-mitigated')=='challenge':tags.append('challenge-header')
    for label,words in [('challenge-page',(b'challenge-platform',b'just a moment...',b'captcha',b'verify you are human')),
                        ('csrf',(b'csrf',b'xsrf')),('route',(b'cannot post /login',)),
                        ('method',(b'method not allowed',)),('access-denied',(b'access denied',b'you have been blocked')),
                        ('session',(b'invalid session',b'session expired')),('content-type',(b'unsupported media type',))]:
        if any(w in data for w in words):tags.append(label)
    logging.warning('Fusion diagnostic v4 edge_header=%s html=%s markers=%s',
        bool(err.headers.get('cf-ray')),err.headers.get_content_type()=='text/html',','.join(tags) or 'none')
    allowed=[m for m in ('GET','POST','HEAD','OPTIONS') if m in (err.headers.get('Allow','') or '').upper().replace(' ','').split(',')]
    logging.warning('Fusion %s HTTP %s allow=%s format=%s',stage,err.code,
                    ','.join(allowed) or 'unspecified',
                    'JSON' if err.headers.get_content_type()=='application/json' else 'other')

from html.parser import HTMLParser
import re, gzip

def valid_token(value):
    return isinstance(value,str) and re.fullmatch(r'[A-Za-z0-9_.~+/=-]{16,512}',value)

class LoginForm(HTMLParser):
    token=None
    def handle_starttag(self,tag,attrs):
        a=dict(attrs)
        for key in ('name','id','property'):
            name=re.sub('[^a-z]','',(a.get(key) or '').lower())
            if name in ('csrf','csrftoken','xsrf','xsrftoken'):
                value=a.get('content') or a.get('value') or a.get('data-token')
                if valid_token(value):self.token=value
        for key in ('data-csrf','data-csrf-token','data-xsrf-token'):
            if valid_token(a.get(key)):self.token=a[key]

def token_from_page(html,headers,jar):
    for key in ('CSRF-Token','X-CSRF-Token','X-XSRF-Token'):
        if valid_token(headers.get(key)):return headers[key],'header'
    form=LoginForm()
    form.feed(html)
    if form.token:return form.token,'form'
    match=re.search(r"""(?i)(?<![\w-])['"]?_?(?:csrf|xsrf)(?:[_-]?token)?['"]?\s*[:=]\s*['"]([a-z0-9_.~+/=-]{16,512})['"]""",html)
    if match:return match[1],'page'
    for c in jar:
        if c.name.lower() in ('xsrf-token','csrf-token','csrftoken') and not c.is_expired() and valid_token(c.value):
            return c.value,'cookie'
    return None,None

class Session(BaseSession):
    def start(self):
        for path in ('/login','/'):
            req=Request(HOST+path,headers={'Accept':'text/html','User-Agent':'AquaWiz-Synology/1.0'})
            try:
                with self.opener.open(req,timeout=8) as r:
                    if r.geturl()!=HOST+path:raise ValueError('unexpected destination')
                    stream=gzip.GzipFile(fileobj=r) if r.headers.get('Content-Encoding','').lower()=='gzip' else r
                    page=stream.read(2000001)
                    if len(page)>2000000:raise ValueError('oversized login page')
                    token,src=token_from_page(page.decode('utf-8','replace'),r.headers,self.jar)
                    logging.info('Fusion v4 GET %s HTTP %s csrf_source=%s session_present=%s',path,r.status,src or 'missing',any(c.name=='connect.sid' for c in self.jar))
                    if token:return token
            except HTTPError as err:
                diagnostic('GET '+path,err)
                if path=='/login' and (err.code in (404,405) or (err.code in (301,302,303,307,308) and err.headers.get('Location') in ('/',HOST+'/'))):continue
                raise
        logging.error('No Fusion CSRF token located. No password sent.')
        raise SignInRejected()

    def read(self,path,body=None,mime=None,headers=None):
        stage='POST /login' if path=='/login' else 'GET measurement log'
        headers=dict(headers or {})
        headers.update({'Accept-Version':'4','Accept':'application/json, text/javascript, */*; q=0.01',
                        'X-Requested-With':'XMLHttpRequest','Accept-Language':'en-US,en;q=0.9'})
        if path=='/login':
            headers['Csrf-Token']=self.start()
            headers['Referer']=HOST+'/login'
        try:
            response=super().read(path,body,mime,headers)
        except HTTPError as err:
            diagnostic(stage,err)
            if err.code==405 and path=='/login':
                logging.error('HTTP 405 on login. Automatic login paused. Use retry-fusion.txt after review.')
                raise SignInRejected() from None
            raise
        except AuthRequired as err:
            logging.warning('Fusion %s requires sign-in or returned HTML (status=%s)',stage,getattr(err.__cause__,'code','unknown'))
            raise
        except Exception as err:
            logging.warning('Fusion %s failed (%s)',stage,type(err).__name__)
            raise
        logging.info('Fusion %s received JSON',stage)
        return response
from fusion import fetch_log,parse_log

class SignInRejected(Exception):pass

def read_tests(conf,known=None,renew=False):
    if conf.is_symlink():raise ValueError('config link')
    os.chmod(conf,0o600)
    path=conf.with_name('.fusion-session')
    if path.is_symlink():raise ValueError('cookie link')
    if renew:path.unlink(missing_ok=True)
    client=Session(path)
    raw=None
    if any(not c.is_expired() for c in client.jar):
        try:raw=fetch_log(client)
        except AuthRequired:client.jar.clear()
    if raw is None:
        data=json.loads(conf.read_text(encoding='utf-8-sig'))
        fields={k:data[k] for k in ('username','password')}
        if not all(isinstance(v,str) and v for v in fields.values()):raise SignInRejected()
        try:
            reply=client.read('/login',json.dumps(dict(fields,remember_me=False),separators=(',',':'),ensure_ascii=False).encode(),'application/json',
                              {'X-Requested-With':'XMLHttpRequest'})
            if not isinstance(reply,dict) or reply.get('invalid') or reply.get('username','').casefold()!=fields['username'].casefold():
                raise SignInRejected()
            if not len(client.jar):raise SignInRejected()
            raw=fetch_log(client)
        except AuthRequired:raise SignInRejected() from None
        except HTTPError as exc:
            if exc.code in (400,422):raise SignInRejected() from None
            raise
        logging.info('Fusion signed in and retrieved measurement log')
    client.save()
    return parse_log(raw,known)
