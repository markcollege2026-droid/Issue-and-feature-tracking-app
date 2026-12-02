"""Single-instance WSGI OAuth broker. Run behind a trusted TLS reverse proxy; see docs/oauth.md."""
import base64
import hashlib
import hmac
import json
import os
import re
import secrets
import sqlite3
import time
import urllib.parse as url
import urllib.request as http

RANDOM = re.compile(r'[A-Za-z0-9_-]{43}\Z')
CODE = re.compile(r'[A-Za-z0-9_-]{1,512}\Z')
CLIENT = re.compile(r'Iv[A-Za-z0-9_.-]{6,126}\Z')


def challenge(verifier):
    return base64.urlsafe_b64encode(hashlib.sha256(verifier.encode('ascii')).digest()).decode().rstrip('=')


class NoRedirect(http.HTTPRedirectHandler):
    def redirect_request(self, *args, **kwargs):
        return None


def github_exchange(fields):
    request = http.Request('https://github.com/login/oauth/access_token', data=url.urlencode(fields).encode(),
                           headers={'Accept': 'application/json', 'Content-Type': 'application/x-www-form-urlencoded'})
    with http.build_opener(NoRedirect).open(request, timeout=12) as response:
        return json.loads(response.read(32768))


class Broker:
    def __init__(self, host, apps, db, exchange=github_exchange, clock=time.time, fingerprints=()):
        if not re.fullmatch(r'[a-z0-9](?:[a-z0-9.-]*[a-z0-9])?\.[a-z]{2,63}', host):
            raise ValueError('Expected a public HTTPS host without a port or path')
        if 'read' not in apps or any(not CLIENT.fullmatch(c) or not s for c, s in apps.values()):
            raise ValueError('Configure valid GitHub App client IDs and server secrets')
        if len({v[0] for v in apps.values()}) != len(apps):
            raise ValueError('Use separate read and write GitHub Apps')
        self.origin = 'https://' + host
        self.redirect = self.origin + '/oauth/github/callback'
        self.apps, self.db, self.exchange, self.clock = apps, db, exchange, clock
        self.links = [{'relation': ['delegate_permission/common.handle_all_urls'], 'target': {
            'namespace': 'android_app', 'package_name': 'dev.repositorytracker', 'sha256_cert_fingerprints': list(fingerprints)}}] if fingerprints else []
        with self.connect() as con:
            con.execute('''CREATE TABLE IF NOT EXISTS attempts (id TEXT PRIMARY KEY, state TEXT NOT NULL, challenge TEXT NOT NULL,
                        mode TEXT NOT NULL, verifier TEXT NOT NULL, expires REAL NOT NULL, result TEXT, code TEXT)''')

    def connect(self):
        return sqlite3.connect(self.db, isolation_level='IMMEDIATE', factory=ClosingConnection)

    def start(self, data):
        state, pkce, mode = (data.get(k) for k in ('state', 'challenge', 'mode'))
        if not all(isinstance(x, str) and RANDOM.fullmatch(x) for x in (state, pkce)) or not isinstance(mode, str) or mode not in self.apps:
            return '400 Bad Request', {'error': 'invalid_request'}, []
        session, verifier = (secrets.token_urlsafe(32) for _ in range(2))
        with self.connect() as con:
            con.execute('DELETE FROM attempts WHERE expires <= ?', (self.clock(),))
            if con.execute('SELECT count(*) FROM attempts').fetchone()[0] >= 10000:
                return '503 Service Unavailable', {'error': 'busy'}, []
            con.execute('INSERT INTO attempts VALUES (?, ?, ?, ?, ?, ?, NULL, NULL)',
                        (session, state, pkce, mode, verifier, self.clock() + 600))
        params = {'client_id': self.apps[mode][0], 'redirect_uri': self.redirect, 'state': session,
                  'code_challenge': challenge(verifier), 'code_challenge_method': 'S256'}
        return '200 OK', {'session': session, 'authorize_url': 'https://github.com/login/oauth/authorize?' + url.urlencode(params)}, []

    def callback(self, query):
        params = url.parse_qs(query, keep_blank_values=True, max_num_fields=12)
        session = one(params, 'state')
        oauth_code, error = one(params, 'code'), one(params, 'error')
        if not RANDOM.fullmatch(session) or (('code' in params) == ('error' in params)) or not ((CODE.fullmatch(oauth_code) if 'code' in params else CODE.fullmatch(error))):
            return '400 Bad Request', {'error': 'invalid_callback'}, []
        with self.connect() as con:
            result = secrets.token_urlsafe(32)
            changed = con.execute('UPDATE attempts SET result=?, code=? WHERE id=? AND expires>? AND result IS NULL',
                                  (result, oauth_code or None, session, self.clock())).rowcount
            if not changed:
                return '400 Bad Request', {'error': 'expired_callback'}, []
            state = con.execute('SELECT state FROM attempts WHERE id=?', (session,)).fetchone()[0]
        # A link (rather than only a redirect) also works when a browser suppresses automatic App Links.
        target = self.origin + '/oauth/return?' + url.urlencode({'state': state, 'result': result})
        return '200 OK', ('<!doctype html><meta name="referrer" content="no-referrer">'
                          '<title>Repo Ledger sign-in</title><p><a href="' + target.replace('&', '&amp;') +
                          '">Return to Repo Ledger</a></p>'), [('Content-Type', 'text/html; charset=utf-8')]

    def redeem(self, data):
        session, verifier, result = (data.get(k) for k in ('session', 'verifier', 'result'))
        if not all(isinstance(x, str) and RANDOM.fullmatch(x) for x in (session, verifier, result)):
            return '400 Bad Request', {'error': 'invalid_request'}, []
        with self.connect() as con:
            con.execute('BEGIN IMMEDIATE')
            row = con.execute('SELECT challenge, result, code, verifier, mode FROM attempts WHERE id=? AND expires>?',
                              (session, self.clock())).fetchone()
            if not row or not row[1] or not hmac.compare_digest(row[0], challenge(verifier)) or not hmac.compare_digest(row[1], result):
                return '400 Bad Request', {'error': 'invalid_session'}, []
            con.execute('DELETE FROM attempts WHERE id=?', (session,))
        _, _, oauth_code, github_verifier, mode = row
        if not oauth_code:
            return '400 Bad Request', {'error': 'access_denied'}, []
        client, secret = self.apps[mode]
        try:
            response = self.exchange(dict(client_id=client, client_secret=secret, code=oauth_code,
                                          redirect_uri=self.redirect, code_verifier=github_verifier))
        except (OSError, ValueError):
            return '502 Bad Gateway', {'error': 'github_unavailable'}, []
        return token_result(response, client, rotating=False)

    def refresh(self, data):
        mode, client, refresh = (data.get(k) for k in ('mode', 'client_id', 'refresh_token'))
        if (not isinstance(mode, str) or mode not in self.apps or client != self.apps[mode][0]
                or not isinstance(refresh, str) or not re.fullmatch(r'ghr_[A-Za-z0-9_]{1,508}', refresh)):
            return '400 Bad Request', {'error': 'invalid_request'}, []
        try:
            response = self.exchange(dict(client_id=client, client_secret=self.apps[mode][1],
                                          grant_type='refresh_token', refresh_token=refresh))
        except (OSError, ValueError):
            return '502 Bad Gateway', {'error': 'github_unavailable'}, []
        return token_result(response, client, rotating=True)

    def __call__(self, env, respond):
        method, path = env['REQUEST_METHOD'], env['PATH_INFO']
        try:
            if method == 'GET' and path == '/.well-known/assetlinks.json':
                status, body, headers = '200 OK', self.links, []
            elif method == 'GET' and path == '/oauth/github/callback':
                query = env.get('QUERY_STRING', '')
                if len(query) > 4096:
                    raise ValueError()
                status, body, headers = self.callback(query)
            elif method == 'GET' and path == '/oauth/return':
                status, body, headers = '200 OK', 'Open Repo Ledger and check that it can open supported links for this host.', [('Content-Type', 'text/plain; charset=utf-8')]
            elif method == 'POST' and path in ('/oauth/start', '/oauth/redeem', '/oauth/refresh'):
                size = int(env.get('CONTENT_LENGTH') or 0)
                if not 0 < size <= 2048 or env.get('CONTENT_TYPE', '').split(';')[0] != 'application/json':
                    raise ValueError()
                data = json.loads(env['wsgi.input'].read(size))
                if not isinstance(data, dict):
                    raise ValueError()
                status, body, headers = {'/oauth/start': self.start, '/oauth/redeem': self.redeem, '/oauth/refresh': self.refresh}[path](data)
            else:
                status, body, headers = '404 Not Found', {'error': 'not_found'}, []
        except (UnicodeError, ValueError):
            status, body, headers = '400 Bad Request', {'error': 'invalid_request'}, []
        except Exception:
            # Never return or log request URLs, OAuth payloads, secrets, or upstream exception text.
            status, body, headers = '503 Service Unavailable', {'error': 'unavailable'}, []
        if not isinstance(body, str):
            body = json.dumps(body, separators=(',', ':'))
            headers.append(('Content-Type', 'application/json'))
        respond(status, headers + [('Cache-Control', 'no-store'), ('Referrer-Policy', 'no-referrer'),
                                    ('Content-Security-Policy', "default-src 'none'; frame-ancestors 'none'"),
                                    ('X-Content-Type-Options', 'nosniff')])
        return [body.encode()]


def token_result(response, client, rotating):
    if not isinstance(response, dict):
        return '502 Bad Gateway', {'error': 'github_unavailable'}, []
    if rotating and response.get('error') == 'bad_refresh_token':
        return '401 Unauthorized', {'error': 'bad_refresh_token'}, []
    token = response.get('access_token')
    refresh = response.get('refresh_token')
    if not isinstance(token, str) or not re.fullmatch(r'ghu_[A-Za-z0-9_]{1,508}', token):
        return ('502 Bad Gateway', {'error': 'github_unavailable'}, []) if rotating else ('400 Bad Request', {'error': 'invalid_code'}, [])
    result = {'access_token': token, 'client_id': client}
    if isinstance(refresh, str) and re.fullmatch(r'ghr_[A-Za-z0-9_]{1,508}', refresh):
        result['refresh_token'] = refresh
    elif rotating:
        return '502 Bad Gateway', {'error': 'github_unavailable'}, []
    for key in ('expires_in', 'refresh_token_expires_in'):
        if type(response.get(key)) is int and 0 < response[key] <= 315_576_000:
            result[key] = response[key]
    return '200 OK', result, []


class ClosingConnection(sqlite3.Connection):
    def __exit__(self, *args):
        try:
            return super().__exit__(*args)
        finally:
            self.close()


def one(values, key):
    entries = values.get(key, [])
    return entries[0] if len(entries) == 1 else ''


def create_app():
    os.umask(0o077)
    apps = {'read': (os.environ['GITHUB_READ_CLIENT_ID'], os.environ['GITHUB_READ_CLIENT_SECRET'])}
    if os.environ.get('GITHUB_WRITE_CLIENT_ID') or os.environ.get('GITHUB_WRITE_CLIENT_SECRET'):
        apps['write'] = (os.environ['GITHUB_WRITE_CLIENT_ID'], os.environ['GITHUB_WRITE_CLIENT_SECRET'])
    fingerprints = tuple(x.strip().upper() for x in os.environ['ANDROID_APP_CERT_SHA256'].split(','))
    if not all(re.fullmatch(r'(?:[A-F0-9]{2}:){31}[A-F0-9]{2}', x) for x in fingerprints):
        raise ValueError('Configure colon-separated Android certificate fingerprints')
    return Broker(os.environ['REPO_LEDGER_OAUTH_HOST'], apps, os.environ['OAUTH_DB_PATH'], fingerprints=fingerprints)
