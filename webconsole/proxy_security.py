"""Narrow request policy for an explicitly configured local private HTTPS proxy.

Forwarded headers establish transport context only, never an authenticated user.
"""
from dataclasses import dataclass
import ipaddress
from private_panel import https_authority

LOOPBACK_NAMES=frozenset(('127.0.0.1','localhost','[::1]'))
TAILNETS = (ipaddress.ip_network('100.64.0.0/10'), ipaddress.ip_network('fd7a:115c:a1e0::/48'))


class ProxyRejected(ValueError):
    pass


@dataclass(frozen=True)
class ProxyContext:
    origin: str
    client_ip: str


def serve_context(*,bind,configured_origin,peer,host,forwarded_proto,forwarded_for,origin=None,method='GET'):
    if bind not in ('127.0.0.1','::1','localhost'):
        raise ProxyRejected('Proxy mode requires a loopback backend.')
    try:
        if not ipaddress.ip_address(peer).is_loopback:
            raise ValueError()
        authority = https_authority(configured_origin)
        if authority is None:
            raise ValueError()
    except ValueError:
        raise ProxyRejected('Invalid trusted HTTPS origin or peer.') from None
    allowed_hosts = (authority,) if ':' in authority else (authority, authority + ':443')
    if host.lower() not in allowed_hosts or forwarded_proto != 'https':
        raise ProxyRejected('Unexpected proxy host or transport.')
    # The trusted proxy must replace forwarding headers. Reject chains/lists.
    try:
        client=ipaddress.ip_address(forwarded_for)
        if not any(client in network for network in TAILNETS):
            raise ValueError()
    except ValueError:
        raise ProxyRejected('Missing or invalid tailnet client address.') from None
    if method not in ('GET','HEAD','OPTIONS') and origin != configured_origin:
        raise ProxyRejected('Cross-origin proxy request rejected.')
    return ProxyContext(configured_origin, str(client))
