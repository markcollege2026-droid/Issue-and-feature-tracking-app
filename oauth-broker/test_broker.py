import io
import json
import os
import re
import tempfile
import unittest
from urllib.parse import parse_qs, urlparse

from broker import Broker, challenge


class BrokerContract(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.sent = []
        self.now = 10000
        self.reply = {'access_token': 'ghu_fixture', 'refresh_token': 'must-not-be-returned'}
        self.app = Broker('login.example.com', {'read': ('Iv23readfixture', 'fixture'), 'write': ('Iv23writefixture', 'write-fixture')},
                          os.path.join(self.tmp.name, 'broker.db'), self.exchange, lambda: self.now)
        self.verifier, self.state = 'v' * 43, 's' * 43

    def exchange(self, fields):
        self.sent.append(fields)
        if isinstance(self.reply, Exception):
            raise self.reply
        return self.reply

    def request(self, path, data=None, query=''):
        body = json.dumps(data).encode() if data is not None else b''
        result = []
        output = self.app({'REQUEST_METHOD': 'POST' if body else 'GET', 'PATH_INFO': path, 'QUERY_STRING': query,
                           'CONTENT_LENGTH': str(len(body)), 'CONTENT_TYPE': 'application/json', 'wsgi.input': io.BytesIO(body)},
                          lambda status, headers: result.extend([status, dict(headers)]))
        self.assertEqual(result[1]['Cache-Control'], 'no-store')
        return result[0], b''.join(output).decode()

    def start(self, mode='read'):
        status, body = self.request('/oauth/start', {'state': self.state, 'challenge': challenge(self.verifier), 'mode': mode, 'client_secret': 'ignored'})
        self.assertEqual(status, '200 OK')
        session = json.loads(body)
        auth = urlparse(session['authorize_url'])
        self.assertEqual((auth.scheme, auth.netloc, auth.path), ('https', 'github.com', '/login/oauth/authorize'))
        params = parse_qs(auth.query)
        self.assertEqual(params['state'], [session['session']])
        self.assertEqual(params['code_challenge_method'], ['S256'])
        self.assertNotIn('scope', params)
        self.assertNotIn('client_secret', params)
        return session['session'], params

    def callback(self, sid, code='code=fixture-code'):
        status, body = self.request('/oauth/github/callback', query=f'state={sid}&{code}')
        self.assertEqual(status, '200 OK')
        self.assertIn(f'/oauth/return?state={self.state}', body)
        self.assertNotIn('fixture-code', body)
        return re.search(r'result=([A-Za-z0-9_-]{43})', body)[1]

    def redeem(self, sid, result, verifier=None):
        return self.request('/oauth/redeem', {'session': sid, 'verifier': verifier or self.verifier, 'result': result})

    def test_success_and_replay(self):
        sid, params = self.start('write')
        result = self.callback(sid)
        self.assertEqual(self.redeem(sid, result, 'x' * 43)[0], '400 Bad Request')
        self.assertEqual(self.redeem(sid, 'x' * 43)[0], '400 Bad Request')
        self.assertEqual(self.request('/oauth/github/callback', query=f'state={sid}&code=replay')[0], '400 Bad Request')
        status, body = self.redeem(sid, result)
        self.assertEqual(status, '200 OK')
        self.assertEqual(json.loads(body), {'access_token': 'ghu_fixture', 'client_id': 'Iv23writefixture'})
        self.assertEqual(self.redeem(sid, result)[0], '400 Bad Request')
        fields, = self.sent
        self.assertEqual(fields['client_secret'], 'write-fixture')
        self.assertEqual(fields['redirect_uri'], 'https://login.example.com/oauth/github/callback')
        self.assertEqual(challenge(fields['code_verifier']), params['code_challenge'][0])

    def test_wrong_missing_duplicate_or_expired_callback(self):
        sid, _ = self.start()
        for query in ('code=test', f'state={sid}', f'state={sid}&state={sid}&code=test',
                      f'state={sid}&code=test&code=again', f'state={"z" * 43}&code=test',
                      f'state={sid}&code=test&error=access_denied'):
            self.assertEqual(self.request('/oauth/github/callback', query=query)[0], '400 Bad Request')
        self.now += 601
        self.assertEqual(self.request('/oauth/github/callback', query=f'state={sid}&code=test')[0], '400 Bad Request')
        self.assertFalse(self.sent)

    def test_rotates_only_the_configured_github_app_refresh_token(self):
        self.reply = {'access_token': 'ghu_second', 'refresh_token': 'ghr_second', 'expires_in': 28800,
                      'refresh_token_expires_in': 16000000, 'client_secret': 'never forward'}
        payload = {'mode': 'write', 'client_id': 'Iv23writefixture', 'refresh_token': 'ghr_first'}
        status, body = self.request('/oauth/refresh', payload)
        self.assertEqual(status, '200 OK')
        self.assertEqual(json.loads(body), {'access_token': 'ghu_second', 'refresh_token': 'ghr_second', 'client_id': 'Iv23writefixture',
                                             'expires_in': 28800, 'refresh_token_expires_in': 16000000})
        self.assertEqual(self.sent[-1], dict(client_id='Iv23writefixture', client_secret='write-fixture',
                                              grant_type='refresh_token', refresh_token='ghr_first'))
        self.assertEqual(self.request('/oauth/refresh', dict(payload, mode='read'))[0], '400 Bad Request')
        self.assertEqual(self.request('/oauth/refresh', dict(payload, refresh_token='github_pat_fixture'))[0], '400 Bad Request')
        self.assertEqual(len(self.sent), 1)
        self.reply = {'error': 'bad_refresh_token', 'error_description': 'private detail'}
        status, body = self.request('/oauth/refresh', payload)
        self.assertEqual((status, json.loads(body)), ('401 Unauthorized', {'error': 'bad_refresh_token'}))
        self.reply = TimeoutError('private details')
        status, body = self.request('/oauth/refresh', payload)
        self.assertEqual((status, json.loads(body)), ('502 Bad Gateway', {'error': 'github_unavailable'}))

    def test_assetlinks_document_uses_the_configured_signer_and_package(self):
        digest = ':'.join(['AB'] * 32)
        self.app = Broker('login.example.com', {'read': ('Iv23readfixture', 'fixture')}, self.app.db,
                          self.exchange, lambda: self.now, fingerprints=(digest,))
        status, body = self.request('/.well-known/assetlinks.json')
        self.assertEqual(status, '200 OK')
        self.assertEqual(json.loads(body), [{
            'relation': ['delegate_permission/common.handle_all_urls'],
            'target': {'namespace': 'android_app', 'package_name': 'dev.repositorytracker', 'sha256_cert_fingerprints': [digest]},
        }])

    def test_denial_and_unfinished_session(self):
        sid, _ = self.start()
        self.assertEqual(self.redeem(sid, 'z' * 43)[0], '400 Bad Request')
        result = self.callback(sid, 'error=access_denied')
        self.assertIn('access_denied', self.redeem(sid, result)[1])
        self.assertFalse(self.sent)

    def test_exchange_error_and_timeout_cannot_redeem_again(self):
        for failure, expected in (({'error': 'bad_verification_code'}, '400 Bad Request'), (TimeoutError('sensitive upstream data'), '502 Bad Gateway')):
            self.reply = failure
            sid, _ = self.start()
            result = self.callback(sid)
            status, body = self.redeem(sid, result)
            self.assertEqual(status, expected)
            self.assertNotIn('sensitive', body)
            self.assertEqual(self.redeem(sid, result)[0], '400 Bad Request')
        self.assertEqual(len(self.sent), 2)
