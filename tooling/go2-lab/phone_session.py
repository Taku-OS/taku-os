"""Per-launch phone transport. The launcher authenticates the ephemeral TLS key
before disclosing the bearer credential. Both services die with this session."""
from datetime import datetime, timedelta, timezone
import hmac
from http.server import ThreadingHTTPServer
import ipaddress
from pathlib import Path
import re
import ssl
import sys


def read_secret():
    value = sys.stdin.readline(66).strip()
    if not re.fullmatch('[0-9a-f]{64}', value):
        raise SystemExit('PHONE_SESSION_REQUIRED')
    return value


def issue(directory, secret):
    from cryptography import x509
    from cryptography.hazmat.primitives import hashes, serialization
    from cryptography.hazmat.primitives.asymmetric import ec

    key = ec.generate_private_key(ec.SECP256R1())
    public = key.public_key().public_bytes(serialization.Encoding.DER,
                                           serialization.PublicFormat.SubjectPublicKeyInfo)
    proof = hmac.digest(bytes.fromhex(secret), public, 'sha256').hex()
    name = x509.Name([x509.NameAttribute(x509.NameOID.COMMON_NAME, proof)])
    now = datetime.now(timezone.utc)
    san = x509.SubjectAlternativeName([x509.IPAddress(ipaddress.ip_address('127.0.0.1'))])
    cert = (x509.CertificateBuilder().subject_name(name).issuer_name(name)
            .public_key(key.public_key()).serial_number(x509.random_serial_number())
            .not_valid_before(now - timedelta(minutes=5)).not_valid_after(now + timedelta(days=30))
            .add_extension(san, critical=False).sign(key, hashes.SHA256()))
    pem = serialization.Encoding.PEM
    # The caller owns a fresh 0700 temporary directory, never shared storage.
    (Path(directory) / 'cert.pem').write_bytes(cert.public_bytes(pem))
    (Path(directory) / 'key.pem').write_bytes(key.private_bytes(
        pem, serialization.PrivateFormat.PKCS8, serialization.NoEncryption()))


def server(port, handler, directory, secret):
    if not re.fullmatch('[0-9a-f]{64}', secret):
        raise ValueError('PHONE_SESSION_REQUIRED')
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.load_cert_chain(Path(directory) / 'cert.pem', Path(directory) / 'key.pem')

    class Authenticated(handler):
        def end_headers(self):
            self.send_header('Connection', 'close')
            self.close_connection = True
            super().end_headers()

        def parse_request(self):
            if not super().parse_request():
                return False
            values = self.headers.get_all('Authorization', [])
            if len(values) != 1 or not hmac.compare_digest(
                    values[0].encode('latin1'), ('Bearer ' + secret).encode()):
                self.send_error(401, 'Unauthorized')
                return False
            return True

    class LocalServer(ThreadingHTTPServer):
        def finish_request(self, request, client_address):
            # Perform handshakes on worker threads with a deadline.
            request.settimeout(5)
            try:
                with context.wrap_socket(request, server_side=True) as stream:
                    super().finish_request(stream, client_address)
                    # Send close_notify before closing a rejected POST with unread bytes.
                    stream.settimeout(1)
                    stream.unwrap().close()
            except OSError:
                # A non-TLS connection, a timeout, or a client that closed early.
                pass

    return LocalServer(('127.0.0.1', port), Authenticated)
