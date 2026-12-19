"""Ephemeral PKCE handoffs. No browser cookie or credential leaves its channel."""
import base64
import collections
import hashlib
import hmac
import re
import secrets
import threading
import time
from urllib.parse import urlencode

REDIRECT = 'io.github.mans230.rdpmonitor://auth/callback'
INVITE_LINK = 'io.github.mans230.rdpmonitor://pair/confirm'
INVITATION_TTL = 300   # A link the owner hands to a phone once; digest stored only.
CONFIRMATION_TTL = 300  # Time for the owner to approve and the app to collect its code.
CODE_TTL = 60          # Authorization codes are ordinary, short-lived PKCE codes.
READ_PATHS = frozenset(('/api/session', '/api/stats', '/api/network', '/api/history', '/api/apps/history', '/api/apps/icon',
    '/api/bandwidth/usage', '/api/docs', '/api/disk/usage', '/api/disk/processes', '/api/search'))
MANAGE_PATHS = READ_PATHS | frozenset(('/api/bandwidth/connections', '/api/security', '/api/proc',
    '/api/sysinfo', '/api/netstat', '/api/services', '/api/backup', '/api/suite-update',
    '/api/setup', '/api/setup/jobs', '/api/setup/browse', '/api/rdp', '/api/settings',
    '/api/traps', '/api/automation', '/api/users', '/api/diag', '/api/audit', '/api/usage'))


class PairingError(ValueError):
    def __init__(self, message, status=400):
        super().__init__(message)
        self.status = status


def challenge(verifier):
    if not isinstance(verifier, str) or not re.fullmatch(r'[A-Za-z0-9._~-]{43,128}', verifier):
        raise PairingError('Invalid app verifier.')
    return base64.urlsafe_b64encode(hashlib.sha256(verifier.encode('ascii')).digest()).decode().rstrip('=')


def _short_token(value):
    """Exactly 43 unpadded base64url characters, as emitted by token_urlsafe(32)."""
    return isinstance(value, str) and re.fullmatch(r'[A-Za-z0-9_-]{43}', value) is not None


def invitation_handoff(invite, authority):
    link = INVITE_LINK + '?host=' + authority + '&invite=' + invite['invitation']
    try:
        from qrcode import make
        from qrcode.image.svg import SvgPathFillImage
    except ImportError:
        # An upgraded installation can still copy the link before installing QR support.
        return {'link': link, 'expires_in': invite['expires_in'], 'qr_svg': None}
    image = make(link, image_factory=SvgPathFillImage)
    return {'link': link, 'expires_in': invite['expires_in'], 'qr_svg': base64.b64encode(image.to_string()).decode('ascii')}


def match_code(challenge_value):
    value = hashlib.sha256(challenge_value.encode('ascii')).hexdigest()[:8].upper()
    return value[:4] + '-' + value[4:]


class Pairings:
    def __init__(self, clock=time.monotonic, capacity=128):
        self.clock, self.capacity = clock, capacity
        self.lock = threading.Lock()
        self.pending, self.codes = {}, {}
        self.invitations = {}
        self.code_requests, self.confirmations = {}, {}
        self.attempts = collections.OrderedDict()

    def _prune(self):
        now = self.clock()
        for mapping in (self.pending, self.codes, self.invitations, self.code_requests, self.confirmations):
            for key in list(mapping):
                if mapping[key]['expires'] <= now:
                    del mapping[key]
        for key in list(self.attempts):
            if self.attempts[key][0] + 60 <= now:
                del self.attempts[key]

    def _limit(self, addr):
        now = self.clock()
        start, count = self.attempts.get(addr, (now, 0))
        if count >= 20:
            raise PairingError('Too many pairing attempts. Retry in a minute.', 429)
        if addr not in self.attempts and len(self.attempts) >= self.capacity * 2:
            raise PairingError('Pairing is busy. Retry later.', 429)
        self.attempts[addr] = (start, count + 1)

    def _require_capacity(self):
        codes_without_request = sum('code_request' not in row for row in self.codes.values())
        if len(self.pending) + len(self.invitations) + len(self.code_requests) + codes_without_request >= self.capacity:
            raise PairingError('Pairing is busy. Retry later.', 429)

    def _issue_code(self, row):
        code = secrets.token_urlsafe(32)
        key = hashlib.sha256(code.encode('ascii')).hexdigest()
        if key in self.codes:
            raise PairingError('Could not issue an app authorization code. Retry.', 503)
        self.codes[key] = dict(row, expires=min(row['expires'], self.clock() + CODE_TTL))
        return code

    def start_code(self, body, addr, origin):
        if (body.get('redirect_uri') != REDIRECT or body.get('code_challenge_method') != 'S256'
                or not _short_token(body.get('code_challenge'))):
            raise PairingError('Invalid app pairing request.')
        with self.lock:
            self._prune()
            self._limit(addr)
            self._require_capacity()
            if len(self.confirmations) >= self.capacity:
                raise PairingError('Pairing is busy. Retry later.', 429)
            request_id = secrets.token_urlsafe(32)
            value = secrets.token_hex(4).upper()
            confirmation = value[:4] + '-' + value[4:]
            if (confirmation in self.confirmations
                    or any(row['request'] == request_id for row in self.confirmations.values())):
                raise PairingError('Could not create an app pairing request. Retry.', 503)
            expires = self.clock() + CONFIRMATION_TTL
            self.code_requests[request_id] = dict(challenge=body['code_challenge'], addr=addr,
                origin=origin, scope='monitoring:read', expires=expires)
            # Reserve the short code through its original expiry, even after collection.
            self.confirmations[confirmation] = dict(request=request_id, expires=expires)
        return {'request': request_id, 'confirmation_code': confirmation, 'expires_in': CONFIRMATION_TTL}

    def approve_code(self, body, origin, actor, credential):
        confirmation = body.get('confirmation_code')
        with self.lock:
            self._prune()
            self._limit(('code_approve', credential))
            if not isinstance(confirmation, str) or not re.fullmatch(r'[0-9A-F]{4}-[0-9A-F]{4}', confirmation):
                raise PairingError('Enter the code shown in RDPMonitor.')
            reservation = self.confirmations.get(confirmation)
            row = self.code_requests.get(reservation['request']) if reservation else None
            if not row or row['origin'] != origin or 'credential' in row:
                raise PairingError('Pairing code expired, is invalid, or was already approved.', 404)
            row.update(actor=actor, credential=credential)
        return {'ok': True}

    def code_status(self, body, addr, origin):
        request_id = body.get('request')
        if not _short_token(request_id):
            raise PairingError('Invalid app pairing request.')
        expected = challenge(body.get('code_verifier'))
        with self.lock:
            row = self.code_requests.get(request_id)
            if (not row or row['expires'] <= self.clock() or row['addr'] != addr or row['origin'] != origin
                    or not hmac.compare_digest(expected, row['challenge'])):
                raise PairingError('App request expired or could not be verified.', 403)
            if 'credential' not in row:
                return {'status': 'pending'}
            code = row.get('approval_code')
            if code is None:
                code = self._issue_code(dict(row, code_request=request_id))
                row['approval_code'] = code
            else:
                issued = self.codes.get(hashlib.sha256(code.encode('ascii')).hexdigest())
                if not issued or issued['expires'] <= self.clock():
                    del self.code_requests[request_id]
                    raise PairingError('App request expired or could not be verified.', 403)
            return {'status': 'approved', 'code': code}

    def begin(self, body, addr, origin):
        scope = body.get('scope', 'monitoring:read')
        if scope not in ('monitoring:read', 'administration'):
            raise PairingError('Invalid app permission scope.')
        if (body.get('redirect_uri') != REDIRECT or body.get('code_challenge_method') != 'S256'
                or not re.fullmatch(r'[A-Za-z0-9_-]{43}', str(body.get('code_challenge', '')))
                or not re.fullmatch(r'[A-Za-z0-9_-]{43}', str(body.get('state', '')))):
            raise PairingError('Invalid app pairing request.')
        with self.lock:
            self._prune()
            self._limit(addr)
            self._require_capacity()
            request_id = secrets.token_urlsafe(24)
            self.pending[request_id] = dict(challenge=body['code_challenge'], state=body['state'],
                                           addr=addr, origin=origin, scope=scope, expires=self.clock() + 600)
            return {'authorization_url': origin + '/mobile/authorize?' + urlencode({'request': request_id}),
                    'confirmation_code': match_code(body['code_challenge'])}

    def describe(self, request_id, addr, origin):
        with self.lock:
            self._prune()
            row = self.pending.get(request_id)
            if not row or row['addr'] != addr or row['origin'] != origin:
                raise PairingError('App request expired or belongs to another device. Start again.', 404)
            return {'confirmation_code': match_code(row['challenge']), 'scope': row['scope'],
                    'expires_in': max(0, int(row['expires'] - self.clock()))}

    def consent(self, request_id, addr, origin, actor, credential, approve):
        with self.lock:
            self._prune()
            row = self.pending.get(request_id)
            if not row or row['addr'] != addr or row['origin'] != origin:
                raise PairingError('App request expired or belongs to another device. Start again.', 404)
            if not approve:
                del self.pending[request_id]
                return {'ok': True, 'denied': True}
            code = self._issue_code(dict(row, actor=actor, credential=credential))
            del self.pending[request_id]
            return {'ok': True, 'redirect_uri': REDIRECT + '?' + urlencode({'state': row['state'], 'code': code})}

    def exchange(self, body, addr, origin):
        if body.get('redirect_uri') != REDIRECT:
            raise PairingError('Invalid app callback.')
        code = body.get('code', '')
        if not isinstance(code, str) or not re.fullmatch(r'[A-Za-z0-9_-]{43}', code):
            raise PairingError('Invalid app authorization code.')
        expected = challenge(body.get('code_verifier'))
        with self.lock:
            self._prune()
            self._limit(addr)
            key = hashlib.sha256(code.encode()).hexdigest()
            row = self.codes.get(key)
            if (not row or row['addr'] != addr or row['origin'] != origin
                    or not hmac.compare_digest(expected, row['challenge'])):
                raise PairingError('App sign-in expired or could not be verified.', 403)
            del self.codes[key]  # Consume atomically after successful verification.
            if 'code_request' in row:
                self.code_requests.pop(row['code_request'], None)
            return row['actor'], row['credential'], row['scope']

    def invite(self, addr, actor, credential):
        """Mint a single-use 5-minute invitation for one phone.

        The owner session material stays server-side; the phone only receives the
        opaque invitation, and only its digest is retained here.
        """
        with self.lock:
            self._prune()
            self._limit(addr)
            self._require_capacity()
            token = secrets.token_urlsafe(32)
            self.invitations[hashlib.sha256(token.encode('ascii')).hexdigest()] = dict(
                scope='monitoring:read', actor=actor, credential=credential,
                expires=self.clock() + INVITATION_TTL)
        return {'invitation': token, 'expires_in': INVITATION_TTL}

    def claim(self, body, addr, origin):
        """Turn an invitation into one ordinary 60-second PKCE authorization code."""
        if (body.get('redirect_uri') != REDIRECT or body.get('code_challenge_method') != 'S256'
                or not _short_token(body.get('invitation'))
                or not _short_token(body.get('code_challenge'))):
            raise PairingError('Invalid app pairing request.')
        with self.lock:
            self._prune()
            self._limit(addr)
            key = hashlib.sha256(body['invitation'].encode('ascii')).hexdigest()
            row = self.invitations.get(key)
            if not row:
                raise PairingError('Invitation expired or already used. Start again.', 403)
            code = self._issue_code(dict(row, challenge=body['code_challenge'], addr=addr, origin=origin))
            del self.invitations[key]
        return {'code': code}
