"""Native invitation hand-off: owner-issued single-use link, ordinary PKCE code."""
import base64
import concurrent.futures
import hashlib
import http.client
import json
from pathlib import Path
import re
import secrets
import shutil
import sys
import unittest
from unittest import mock
import xml.etree.ElementTree as ET

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'webconsole'))
sys.path.insert(0, str(Path(__file__).resolve().parent))
from mobile_pairing import (CODE_TTL, INVITATION_TTL, Pairings, PairingError, REDIRECT,
                            challenge)
import test_passkey_auth as passkey_fixtures
from test_passkey_auth import Authenticator

TOKEN = re.compile(r'[A-Za-z0-9_-]{43}')


class InvitationBoundaryTests(unittest.TestCase):
    def setUp(self):
        self.now = 1000
        self.pairings = Pairings(clock=lambda: self.now, capacity=3)
        self.origin, self.addr = 'https://test.tail.ts.net', '100.64.1.1'
        self.verifier = secrets.token_urlsafe(32)
        self.challenge_value = challenge(self.verifier)

    def invite(self):
        return self.pairings.invite(self.addr, 'owner', 'passkey:test')['invitation']

    def claim_body(self, token, **changes):
        return dict(invitation=token, code_challenge=self.challenge_value,
                    code_challenge_method='S256', redirect_uri=REDIRECT) | changes

    def test_invitation_is_43_chars_bounded_and_stored_as_digest_only(self):
        result = self.pairings.invite(self.addr, 'owner', 'passkey:test')
        self.assertEqual(set(result), {'invitation', 'expires_in'})
        self.assertIs(type(result['expires_in']), int)
        self.assertEqual(result['expires_in'], INVITATION_TTL)
        self.assertEqual(INVITATION_TTL, 300)
        self.assertRegex(result['invitation'], '^' + TOKEN.pattern + '$')
        digest = hashlib.sha256(result['invitation'].encode('ascii')).hexdigest()
        self.assertEqual(list(self.pairings.invitations), [digest])
        row = self.pairings.invitations[digest]
        self.assertEqual(row['scope'], 'monitoring:read')
        self.assertEqual(row['expires'], self.now + 300)
        self.assertNotIn(result['invitation'], json.dumps(self.pairings.invitations))

    def test_claim_requires_exact_callback_s256_and_43_char_values(self):
        invitation = self.invite()
        for changes in ({'redirect_uri': 'https://evil.test'}, {'code_challenge_method': 'plain'},
                        {'code_challenge': 'a' * 42}, {'code_challenge': 'a' * 44},
                        {'invitation': 'short'}, {'invitation': '+' * 43}):
            with self.subTest(changes=changes), self.assertRaises(PairingError) as error:
                self.pairings.claim(self.claim_body(invitation, **changes), self.addr, self.origin)
            self.assertEqual(error.exception.status, 400)
        # A rejected attempt must not burn the invitation.
        self.assertEqual(list(self.pairings.claim(self.claim_body(invitation), self.addr,
                                                 self.origin)), ['code'])

    def test_claimed_code_is_43_chars_bound_to_claim_addr_origin_and_challenge(self):
        invitation = self.invite()
        code = self.pairings.claim(self.claim_body(invitation), self.addr, self.origin)['code']
        self.assertRegex(code, '^' + TOKEN.pattern + '$')
        exchange = dict(code=code, code_verifier=self.verifier, redirect_uri=REDIRECT)
        with self.assertRaises(PairingError): self.pairings.exchange(exchange, '100.64.9.9', self.origin)
        with self.assertRaises(PairingError): self.pairings.exchange(exchange, self.addr, 'https://other.tail.ts.net')
        with self.assertRaises(PairingError): self.pairings.exchange(
            exchange | {'code_verifier': secrets.token_urlsafe(32)}, self.addr, self.origin)
        self.assertEqual(self.pairings.exchange(exchange, self.addr, self.origin),
                         ('owner', 'passkey:test', 'monitoring:read'))
        with self.assertRaises(PairingError): self.pairings.exchange(exchange, self.addr, self.origin)

    def test_invitation_is_single_use_and_expires_with_their_codes(self):
        invitation = self.invite()
        self.pairings.claim(self.claim_body(invitation), self.addr, self.origin)
        with self.assertRaises(PairingError) as error:
            self.pairings.claim(self.claim_body(invitation), self.addr, self.origin)
        self.assertEqual(error.exception.status, 403)
        stale = self.invite()
        self.now += INVITATION_TTL
        with self.assertRaises(PairingError): self.pairings.claim(self.claim_body(stale), self.addr, self.origin)
        self.assertEqual(self.pairings.invitations, {})
        live = self.invite()
        code = self.pairings.claim(self.claim_body(live), self.addr, self.origin)['code']
        self.now += CODE_TTL
        with self.assertRaises(PairingError): self.pairings.exchange(
            dict(code=code, code_verifier=self.verifier, redirect_uri=REDIRECT), self.addr, self.origin)

    def test_parallel_claim_produces_one_winner_and_one_code(self):
        invitation = self.invite()
        def claim(_):
            try:
                return self.pairings.claim(self.claim_body(invitation), self.addr, self.origin)['code']
            except PairingError:
                return None
        with concurrent.futures.ThreadPoolExecutor(max_workers=8) as pool:
            codes = [code for code in pool.map(claim, range(8)) if code]
        self.assertEqual(len(codes), 1)
        self.assertEqual(len(self.pairings.codes), 1)
        self.assertEqual(self.pairings.invitations, {})

    def test_invitation_store_is_bounded_and_rate_limited(self):
        for _ in range(3): self.invite()
        with self.assertRaises(PairingError) as error: self.invite()
        self.assertEqual(error.exception.status, 429)
        self.assertLessEqual(len(self.pairings.invitations), 3)
        wide = Pairings(clock=lambda: self.now, capacity=128)
        for _ in range(20): wide.invite(self.addr, 'owner', 'passkey:test')
        with self.assertRaises(PairingError) as error: wide.invite(self.addr, 'owner', 'passkey:test')
        self.assertEqual(error.exception.status, 429)
        self.assertEqual(len(wide.invitations), 20)

    def test_errors_never_echo_invitation_codes_or_credentials(self):
        invitation = self.invite()
        self.pairings.claim(self.claim_body(invitation), self.addr, self.origin)
        with self.assertRaises(PairingError) as error:
            self.pairings.claim(self.claim_body(invitation), self.addr, self.origin)
        self.assertEqual(error.exception.status, 403)
        self.assertNotIn(invitation, str(error.exception))
        bogus = secrets.token_urlsafe(32)
        with self.assertRaises(PairingError) as error:
            self.pairings.claim(self.claim_body(bogus), self.addr, self.origin)
        self.assertNotIn(bogus, str(error.exception))
        self.assertNotIn('passkey:', str(error.exception))


class MobileInvitationHTTPTests(unittest.TestCase):
    def setUp(self):
        passkey_fixtures.PasskeyHTTPTests.setUp(self)
        self.saved_mobile = self.wc._mobile_pairings
        self.wc._mobile_pairings = Pairings()
        self.origin = 'https://android-test.example.test:8443'
        self.wc.STATE.update(passkey_origin=self.origin, trusted_proxy_origin=self.origin,
                             passkey_local_test=False, mobile_pairing_enabled=True,
                             passkey_db=str(Path(self.temp.name) / 'mobile-proxy.db'))
        self.store = self.wc.passkey_store()
        self.proxy = {'Host': 'android-test.example.test:8443', 'Origin': self.origin,
                      'X-Forwarded-Proto': 'https', 'X-Forwarded-For': '100.64.1.1'}

    def tearDown(self):
        self.wc._mobile_pairings = self.saved_mobile
        passkey_fixtures.PasskeyHTTPTests.tearDown(self)

    def request(self, method, path, body=None, cookie='', headers=None):
        return passkey_fixtures.PasskeyHTTPTests.request(self, method, path, body, cookie,
                                                         self.proxy | (headers or {}))

    def owner(self, actor='owner'):
        auth = Authenticator(self.origin)
        _, headers, options = self.request('POST', '/api/auth/register/begin', {})
        status, _, result = self.request('POST', '/api/auth/register/complete',
            {'credential': auth.response(options, True)}, headers['Set-Cookie'].split(';')[0])
        self.assertEqual(status, 200)
        # Approval is ONLY for this generated fixture key, in a temporary TEST DB.
        fingerprint = self.store.approve(result['pending_id'], actor)
        _, headers, options = self.request('POST', '/api/auth/login/begin', {})
        status, headers, result = self.request('POST', '/api/auth/login/complete',
            {'credential': auth.response(options)}, headers['Set-Cookie'].split(';')[0])
        self.assertEqual(status, 200)
        return headers['Set-Cookie'].split(';')[0], result['csrf'], fingerprint

    def page(self, path):
        connection = http.client.HTTPConnection('127.0.0.1', self.port, timeout=5)
        connection.request('GET', path, None, self.proxy)
        response = connection.getresponse()
        data = response.read()
        headers = dict(response.getheaders())
        connection.close()
        return response.status, headers, data

    def invite(self, cookie, csrf):
        return self.request('POST', '/api/mobile/v1/invitations', {}, cookie,
                            {'X-CSRF-Token': csrf} if csrf else {})

    def claim(self, invitation, verifier, **changes):
        body = dict(invitation=invitation, code_challenge=challenge(verifier),
                    code_challenge_method='S256', redirect_uri=REDIRECT) | changes
        return self.request('POST', '/api/mobile/v1/invitations/claim', body)

    def test_invitation_requires_owner_browser_session_exact_origin_and_csrf(self):
        self.assertEqual(self.invite('', '')[0], 401)
        cookie, csrf, fingerprint = self.owner()
        self.assertEqual(self.invite(cookie, '')[0], 403)
        status, _, data = self.request('POST', '/api/mobile/v1/invitations', {}, cookie,
            {'Origin': 'https://evil.test', 'X-CSRF-Token': csrf})
        self.assertEqual(status, 421)
        operator, operator_csrf, _ = self.owner('operator:test')
        self.assertEqual(self.invite(operator, operator_csrf)[0], 403)
        mobile_sid, _ = self.wc.create_session('100.64.1.1', 'owner', 'passkey:' + fingerprint,
                                               mobile=True, mobile_scope='administration')
        self.assertEqual(self.invite('rdpwc_session=' + mobile_sid, '')[0], 403)
        status, headers, data = self.invite(cookie, csrf)
        self.assertEqual(status, 201)
        self.assertEqual(set(data), {'invitation', 'expires_in', 'link', 'qr_svg'})
        self.assertRegex(data['invitation'], '^' + TOKEN.pattern + '$')
        self.assertEqual(data['expires_in'], 300)
        self.assertEqual(data['link'], 'io.github.mans230.rdpmonitor://pair/confirm'
                         '?host=android-test.example.test:8443&invite=' + data['invitation'])
        svg = ET.fromstring(base64.b64decode(data['qr_svg'], validate=True))
        self.assertIsNotNone(svg.find('{http://www.w3.org/2000/svg}path'))
        self.assertIn('no-store', headers.get('Cache-Control', ''))
        self.wc.STATE['mobile_pairing_enabled'] = False
        self.assertEqual(self.invite(cookie, csrf)[0], 404)
        self.assertEqual(self.request('GET', '/health')[2]['mobile_pairing'], False)

    def test_claim_then_exchange_keeps_ordinary_monitoring_session(self):
        cookie, csrf, _ = self.owner()
        _, _, invited = self.invite(cookie, csrf)
        verifier = secrets.token_urlsafe(32)
        self.assertEqual(self.claim(invited['invitation'], verifier,
                                    redirect_uri='https://evil.test', code_challenge_method='plain')[0], 400)
        status, _, claimed = self.claim(invited['invitation'], verifier)
        self.assertEqual(status, 201)
        self.assertEqual(set(claimed), {'code'})
        self.assertRegex(claimed['code'], '^' + TOKEN.pattern + '$')
        exchange = dict(code=claimed['code'], code_verifier=verifier, redirect_uri=REDIRECT)
        self.assertEqual(self.request('POST', '/api/mobile/v1/exchange',
            exchange | {'code_verifier': secrets.token_urlsafe(32)})[0], 403)
        status, headers, app = self.request('POST', '/api/mobile/v1/exchange', exchange)
        self.assertEqual(status, 200)
        self.assertEqual(app['scope'], 'monitoring:read')
        self.assertIn('; Secure', headers['Set-Cookie'])
        mobile = headers['Set-Cookie'].split(';')[0]
        self.assertEqual(self.request('GET', '/api/stats', cookie=mobile)[0], 200)
        self.assertEqual(self.request('GET', '/api/setup', cookie=mobile)[0], 403)
        # Single use on both hops; failures never echo the invitation or owner material.
        status, _, replay = self.claim(invited['invitation'], verifier)
        self.assertEqual(status, 403)
        self.assertNotIn(invited['invitation'], json.dumps(replay))
        self.assertNotIn('passkey:', json.dumps(replay))
        self.assertEqual(self.request('POST', '/api/mobile/v1/exchange', exchange)[0], 403)

    def test_revoked_owner_passkey_blocks_invitation_redeem(self):
        cookie, csrf, fingerprint = self.owner()
        _, _, invited = self.invite(cookie, csrf)
        verifier = secrets.token_urlsafe(32)
        self.store.revoke(fingerprint)
        self.assertEqual(self.invite(cookie, csrf)[0], 401)
        status, _, claimed = self.claim(invited['invitation'], verifier)
        self.assertEqual(status, 201)
        self.assertEqual(self.request('POST', '/api/mobile/v1/exchange',
            dict(code=claimed['code'], code_verifier=verifier, redirect_uri=REDIRECT))[0], 403)

    def test_pair_phone_alias_serves_local_page_with_no_store_headers(self):
        page = Path(self.temp.name) / 'mobile_pair_phone.html'
        page.write_text('<!doctype html><title>Pair phone</title>', encoding='utf-8')
        shutil.copyfile(Path(self.wc.BASE_DIR) / 'mobile_authorize.html',
                        Path(self.temp.name) / 'mobile_authorize.html')
        self.wc.STATE['mobile_pairing_enabled'] = False
        self.assertEqual(self.page('/mobile/pair-phone')[0], 404)
        self.wc.STATE['mobile_pairing_enabled'] = True
        with mock.patch.object(self.wc, 'BASE_DIR', self.temp.name):
            status, headers, body = self.page('/mobile/pair-phone')
            self.assertEqual(status, 200)
            self.assertIn(b'Pair phone', body)
            self.assertEqual(headers.get('Cache-Control'), 'no-store')
            self.assertEqual(headers.get('Content-Type'), 'text/html; charset=utf-8')
            self.assertEqual(headers.get('X-Content-Type-Options'), 'nosniff')
            self.assertEqual(headers.get('X-Frame-Options'), 'DENY')
            self.assertEqual(headers.get('Referrer-Policy'), 'no-referrer')
            self.assertIn('frame-ancestors', headers.get('Content-Security-Policy', ''))
            self.assertEqual(self.page('/mobile/authorize')[0], 200)
            page.unlink()
            status, headers, _ = self.page('/mobile/pair-phone')
            self.assertEqual(status, 404)
            self.assertEqual(headers.get('Cache-Control'), 'no-store')

if __name__ == '__main__': unittest.main()
