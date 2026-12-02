"""Code pairing with isolated passkey, address, and clock fixtures."""
from concurrent.futures import ThreadPoolExecutor
import secrets
import unittest
from unittest import mock

import test_mobile_pairing as mobile_fixtures
from mobile_pairing import Pairings, PairingError, REDIRECT, challenge


def start_body(verifier):
    return {'code_challenge': challenge(verifier), 'code_challenge_method': 'S256',
            'redirect_uri': REDIRECT}


class CodePairingTests(unittest.TestCase):
    def setUp(self):
        self.now = 1000
        self.pairings = Pairings(clock=lambda: self.now)
        self.verifier = secrets.token_urlsafe(32)
        self.origin = 'https://android-test.tail.ts.net'
        self.addr = '100.64.1.1'

    def start(self):
        return self.pairings.start_code(start_body(self.verifier), self.addr, self.origin)

    def approve(self, start, origin=None):
        return self.pairings.approve_code({'confirmation_code': start['confirmation_code']},
                                          origin or self.origin, 'owner', 'passkey:test')

    def poll(self, start):
        return self.pairings.code_status({'request': start['request'], 'code_verifier': self.verifier},
                                         self.addr, self.origin)

    def test_expiry_before_approval_and_between_approval_and_collection(self):
        start = self.start()
        self.now += start['expires_in']
        with self.assertRaises(PairingError):
            self.approve(start)
        with self.assertRaises(PairingError):
            self.poll(start)
        start = self.start()
        with self.assertRaises(PairingError):
            self.approve(start, 'https://other.tail.ts.net')
        self.approve(start)
        self.now += start['expires_in']
        with self.assertRaises(PairingError):
            self.poll(start)

    def test_exchange_code_expires_at_earlier_deadline(self):
        for elapsed, remaining in ((0, 60), (299, 1)):
            with self.subTest(elapsed=elapsed):
                start = self.start()
                self.now += elapsed
                self.approve(start)
                code = self.poll(start)['code']
                self.now += remaining
                with self.assertRaises(PairingError):
                    self.pairings.exchange({'code': code, 'code_verifier': self.verifier,
                                            'redirect_uri': REDIRECT}, self.addr, self.origin)

    def test_confirmation_collision_cannot_replace_or_reuse_an_active_reservation(self):
        with mock.patch('mobile_pairing.secrets.token_hex', return_value='abcd1234'):
            start = self.start()
            with self.assertRaises(PairingError):
                self.start()
            self.approve(start)
            self.assertEqual(self.poll(start)['status'], 'approved')
            with self.assertRaises(PairingError):
                self.start()
            with self.assertRaises(PairingError):
                self.approve(start)
            self.now += start['expires_in']
            self.assertEqual(self.start()['confirmation_code'], 'ABCD-1234')

    def test_parallel_status_returns_one_code_and_exchange_still_consumes_it(self):
        start = self.start()
        self.approve(start)

        with ThreadPoolExecutor(max_workers=8) as pool:
            codes = list(pool.map(lambda _: self.poll(start)['code'], range(8)))
        self.assertEqual(len(set(codes)), 1)
        body = {'code': codes[0], 'code_verifier': self.verifier, 'redirect_uri': REDIRECT}
        self.pairings.exchange(body, self.addr, self.origin)
        with self.assertRaises(PairingError):
            self.poll(start)
        with self.assertRaises(PairingError):
            self.pairings.exchange(body, self.addr, self.origin)

    def test_confirmation_reservations_are_bounded_after_exchange(self):
        self.pairings = Pairings(clock=lambda: self.now, capacity=1)
        start = self.start()
        self.approve(start)
        code = self.poll(start)['code']
        self.pairings.exchange({'code': code, 'code_verifier': self.verifier,
                                'redirect_uri': REDIRECT}, self.addr, self.origin)
        with self.assertRaises(PairingError) as error:
            self.start()
        self.assertEqual(error.exception.status, 429)
        self.now += start['expires_in']
        self.start()


class CodePairingHTTPTests(unittest.TestCase):
    setUp = mobile_fixtures.MobileHTTPTests.setUp
    tearDown = mobile_fixtures.MobileHTTPTests.tearDown
    request = mobile_fixtures.MobileHTTPTests.request
    owner = mobile_fixtures.MobileHTTPTests.owner

    def test_distinct_windows_and_phone_addresses_with_scoped_single_use_exchange(self):
        cookie, csrf, fingerprint = self.owner()
        phone = {'X-Forwarded-For': '100.64.1.2'}
        windows = {'X-CSRF-Token': csrf}
        verifier = secrets.token_urlsafe(32)
        start_path = '/api/mobile/v1/code/start'
        approve_path = '/api/mobile/v1/code/approve'
        status_path = '/api/mobile/v1/code/status'
        exchange_path = '/api/mobile/v1/exchange'

        for invalid in ({'code_challenge_method': 'plain'}, {'redirect_uri': 'https://example.test'},
                        {'code_challenge': []}):
            self.assertEqual(self.request('POST', start_path, start_body(verifier) | invalid,
                                          headers=phone)[0], 400)
        self.wc.STATE['mobile_pairing_enabled'] = False
        for path in (start_path, approve_path, status_path):
            self.assertEqual(self.request('POST', path, {})[0], 404)
        self.wc.STATE['mobile_pairing_enabled'] = True
        for path in (start_path, approve_path, status_path):
            self.assertEqual(self.request('POST', path, {}, headers={'Origin': 'https://other.test'})[0], 421)

        status, headers, start = self.request('POST', start_path,
            start_body(verifier) | {'scope': 'administration'}, headers=phone)
        self.assertEqual(status, 201)
        self.assertIn('no-store', headers['Cache-Control'])
        self.assertEqual(set(start), {'request', 'confirmation_code', 'expires_in'})
        self.assertRegex(start['request'], r'^[A-Za-z0-9_-]{32,}$')
        self.assertRegex(start['confirmation_code'], r'^[0-9A-F]{4}-[0-9A-F]{4}$')
        self.assertEqual(start['expires_in'], 300)
        poll = {'request': start['request'], 'code_verifier': verifier}
        for _ in range(21):
            status, _, pending = self.request('POST', status_path, poll, headers=phone)
            self.assertEqual((status, pending), (200, {'status': 'pending'}))
        self.assertEqual(self.request('POST', status_path, poll)[0], 403)
        self.assertEqual(self.request('POST', status_path, poll | {'code_verifier': 'x' * 43},
                                      headers=phone)[0], 403)

        approval = {'confirmation_code': start['confirmation_code']}
        self.assertEqual(self.request('POST', approve_path, approval)[0], 401)
        self.assertEqual(self.request('POST', approve_path, approval, cookie)[0], 403)
        sid, mobile_csrf = self.wc.create_session(
            '100.64.1.1', 'owner', 'passkey:' + fingerprint, mobile=True, mobile_scope='administration')
        self.assertEqual(self.request('POST', approve_path, approval, 'rdpwc_session=' + sid,
                                      {'X-CSRF-Token': mobile_csrf})[0], 403)
        status, _, result = self.request('POST', approve_path, approval, cookie, windows)
        self.assertEqual((status, result), (200, {'ok': True}))
        self.assertEqual(self.request('POST', approve_path, approval, cookie, windows)[0], 404)
        self.assertEqual(self.request('POST', status_path, poll | {'code_verifier': 'x' * 43},
                                      headers=phone)[0], 403)
        status, headers, approved = self.request('POST', status_path, poll, headers=phone)
        self.assertEqual(status, 200)
        self.assertIn('no-store', headers['Cache-Control'])
        self.assertNotIn('Set-Cookie', headers)
        self.assertEqual(set(approved), {'status', 'code'})
        self.assertEqual(approved['status'], 'approved')
        self.assertRegex(approved['code'], r'^[A-Za-z0-9_-]{43}$')
        self.assertEqual(self.request('POST', status_path, poll, headers=phone)[2], approved)
        exchange = {'code': approved['code'], 'code_verifier': verifier, 'redirect_uri': REDIRECT}
        self.assertEqual(self.request('POST', exchange_path, exchange)[0], 403)
        status, headers, result = self.request('POST', exchange_path, exchange, headers=phone)
        self.assertEqual(status, 200)
        self.assertEqual(result['scope'], 'monitoring:read')
        mobile = headers['Set-Cookie'].split(';')[0]
        self.assertEqual(self.request('GET', '/api/stats', cookie=mobile, headers=phone)[0], 200)
        self.assertEqual(self.request('GET', '/api/setup', cookie=mobile, headers=phone)[0], 403)
        self.assertEqual(self.request('POST', exchange_path, exchange, headers=phone)[0], 403)

    def test_revoked_approving_passkey_blocks_exchange(self):
        cookie, csrf, fingerprint = self.owner()
        verifier = secrets.token_urlsafe(32)
        _, _, start = self.request('POST', '/api/mobile/v1/code/start', start_body(verifier))
        approval = {'confirmation_code': start['confirmation_code']}
        status, _, _ = self.request('POST', '/api/mobile/v1/code/approve', approval,
                                    cookie, {'X-CSRF-Token': csrf})
        self.assertEqual(status, 200)
        self.store.revoke(fingerprint)
        _, _, approved = self.request('POST', '/api/mobile/v1/code/status',
                                      {'request': start['request'], 'code_verifier': verifier})
        status, headers, _ = self.request('POST', '/api/mobile/v1/exchange',
            {'code': approved['code'], 'code_verifier': verifier, 'redirect_uri': REDIRECT})
        self.assertEqual(status, 403)
        self.assertNotIn('Set-Cookie', headers)

    def test_phone_needs_no_browser_session_and_gains_only_scoped_pkce_access(self):
        """The owner approves in a browser; the phone never receives a browser credential."""
        cookie, csrf, _fingerprint = self.owner()
        phone = {'X-Forwarded-For': '100.64.1.7'}
        verifier = secrets.token_urlsafe(32)

        status, headers, start = self.request('POST', '/api/mobile/v1/code/start', start_body(verifier), headers=phone)
        self.assertEqual(status, 201)
        self.assertNotIn('Set-Cookie', headers)
        self.assertEqual(set(start), {'request', 'confirmation_code', 'expires_in'})

        status, headers, pending = self.request('POST', '/api/mobile/v1/code/status',
            {'request': start['request'], 'code_verifier': verifier}, headers=phone)
        self.assertEqual((status, pending), (200, {'status': 'pending'}))
        self.assertNotIn('Set-Cookie', headers)

        # The owner approves from the desktop browser with their passkey session.
        self.assertEqual(self.request('POST', '/api/mobile/v1/code/approve',
            {'confirmation_code': start['confirmation_code']}, cookie, {'X-CSRF-Token': csrf})[0], 200)

        status, headers, approved = self.request('POST', '/api/mobile/v1/code/status',
            {'request': start['request'], 'code_verifier': verifier}, headers=phone)
        self.assertEqual((status, set(approved)), (200, {'status', 'code'}))
        self.assertEqual(approved['status'], 'approved')
        self.assertNotIn('Set-Cookie', headers)

        exchange = {'code': approved['code'], 'code_verifier': verifier, 'redirect_uri': REDIRECT}
        status, headers, session = self.request('POST', '/api/mobile/v1/exchange', exchange, headers=phone)
        self.assertEqual(status, 200)
        self.assertEqual(session['scope'], 'monitoring:read')
        self.assertIn('HttpOnly', headers['Set-Cookie'])
        self.assertIn('Secure', headers['Set-Cookie'])
        mobile = headers['Set-Cookie'].split(';')[0]

        self.assertEqual(self.request('GET', '/api/stats', cookie=mobile, headers=phone)[0], 200)
        self.assertEqual(self.request('GET', '/api/setup', cookie=mobile, headers=phone)[0], 403)
        self.assertEqual(self.request('GET', '/api/mobile/v1/sessions', cookie=mobile, headers=phone)[0], 403)

        # Replay from the same phone and from another address both fail.
        self.assertEqual(self.request('POST', '/api/mobile/v1/exchange', exchange, headers=phone)[0], 403)
        self.assertEqual(self.request('POST', '/api/mobile/v1/exchange', exchange,
                                      headers={'X-Forwarded-For': '100.64.1.8'})[0], 403)
        self.assertEqual(self.request('POST', '/api/mobile/v1/code/status',
                                      {'request': start['request'], 'code_verifier': verifier}, headers=phone)[0], 403)

    def test_approved_code_that_is_never_collected_expires(self):
        cookie, csrf, _fingerprint = self.owner()
        phone = {'X-Forwarded-For': '100.64.1.9'}
        clock = {'now': 1000}
        self.wc._mobile_pairings = Pairings(clock=lambda: clock['now'])
        verifier = secrets.token_urlsafe(32)
        _, _, start = self.request('POST', '/api/mobile/v1/code/start', start_body(verifier), headers=phone)
        approval = {'confirmation_code': start['confirmation_code']}
        self.assertEqual(self.request('POST', '/api/mobile/v1/code/approve', approval, cookie,
                                      {'X-CSRF-Token': csrf})[0], 200)
        self.assertEqual(self.request('POST', '/api/mobile/v1/code/status',
            {'request': start['request'], 'code_verifier': verifier}, headers=phone)[0], 200)
        clock['now'] += start['expires_in'] + 1
        self.assertEqual(self.request('POST', '/api/mobile/v1/code/status',
            {'request': start['request'], 'code_verifier': verifier}, headers=phone)[0], 403)
        self.assertEqual(self.request('POST', '/api/mobile/v1/code/approve', approval, cookie,
                                      {'X-CSRF-Token': csrf})[0], 404)


if __name__ == '__main__':
    unittest.main()
