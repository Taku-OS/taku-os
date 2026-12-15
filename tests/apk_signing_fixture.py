"""Build APK signing blocks for package-contract fixtures.

The block carries a real certificate but a placeholder signature: the image
verifiers only read *which* certificate signed a component. Never use these
APKs where cryptographic signature verification is expected.
"""
import io
import ssl
import struct
import zipfile

V2_BLOCK_ID = 0x7109871a

# Throwaway self-signed certificate (its private key was discarded at creation).
# Stands in for a second, unrelated platform key in negative tests.
OTHER_CERTIFICATE = '''-----BEGIN CERTIFICATE-----
MIIDZTCCAk2gAwIBAgIUR8oPH/TpzpCdSH6em0CrH4iH5kYwDQYJKoZIhvcNAQEL
BQAwQjEkMCIGA1UEAwwbVGFrdSBmaXh0dXJlIG90aGVyIHBsYXRmb3JtMRowGAYD
VQQKDBFUYWt1IHRlc3QgZml4dHVyZTAeFw0yNjEyMDIwMzU3NDJaFw0zNjExMjkw
MzU3NDJaMEIxJDAiBgNVBAMMG1Rha3UgZml4dHVyZSBvdGhlciBwbGF0Zm9ybTEa
MBgGA1UECgwRVGFrdSB0ZXN0IGZpeHR1cmUwggEiMA0GCSqGSIb3DQEBAQUAA4IB
DwAwggEKAoIBAQCpyI0c5qdRMKERuZdgfhSLVwg8Ow+5tPcwQECTBtN28UjYiMDJ
KvbU514g9AQ848ezMLFdIJWkv7YWyLcNtBoZTusOp39fdfAnRTg9HV/4nX/9Hj1W
/Ldm0TMAXz4nvaqjhrv3G2e3hh1+/moI00+/ilT7fKfEjRZNPt0PmCw4O7cvpDWA
a+0/2Rh3hLJ/m+6VOGNJSIzevVXoE0zOR60wXS2MEdb4wMaSFyQXT2x1IYZsL36Z
UTVy6G0RXoEmcn/2yHs8kaRAJRJCJDdVJqU+RxS/hbLDo/7Txrg7khHO43f6DpAA
KL97BmSfR7AIJNfJ34h5GrmH8fxq0eRkgmzdAgMBAAGjUzBRMB0GA1UdDgQWBBRT
hgtEFJA7Y+MNjGxRPY/mSN871TAfBgNVHSMEGDAWgBRThgtEFJA7Y+MNjGxRPY/m
SN871TAPBgNVHRMBAf8EBTADAQH/MA0GCSqGSIb3DQEBCwUAA4IBAQAas1TiFljt
mfUsEdg666tR38shaOGenRu1tThNCA/4747yJB68g8RFYkREfwZek6A0FSVtY5iv
Fcom1VCzAt6nG/mq/8omJtMY8H8argxwHj2Ttr5dhoI5SgkwT4Q2729oM98MkdIv
7Wh50cFiHGFPyq3zEfx4bK3//ETUoJKOrFNqVF7xLAC9JKgRV1mERCp6Ea4Q3ak2
YGxFi7y5XsNH+ntoWmlJ+Um2ghhv6Lx40B8x1yeBrOU5ax2PKHhuSsUdJL8Vy7Uc
JKE6X7Nc6014sEzbTulrTZoPK+GUr7MDmrGLQ5IbU7HeNVLao1pGrOBc6AxKK5B9
5rofrVY9hIvq
-----END CERTIFICATE-----
'''


def _lp(data):
    return struct.pack('<I', len(data)) + data


V3_BLOCK_ID = 0xf05368c0
V31_BLOCK_ID = 0x1b93ad61


def signing_block(der, schemes=None):
    """schemes: list of (block id, DER certificate); defaults to one v2 signer."""
    pairs = b''
    for block_id, certificate in schemes or [(V2_BLOCK_ID, der)]:
        signed_data = _lp(b'') + _lp(_lp(certificate)) + _lp(b'')
        signer = _lp(signed_data) + _lp(b'') + _lp(b'fixture-public-key')
        value = _lp(_lp(signer))
        pairs += struct.pack('<QI', len(value) + 4, block_id) + value
    size = len(pairs) + 8 + 16
    return struct.pack('<Q', size) + pairs + struct.pack('<Q', size) + b'APK Sig Block 42'


def as_zip(content):
    if content[:4] == b'PK\x03\x04':
        return content
    memory = io.BytesIO()
    with zipfile.ZipFile(memory, 'w') as archive:
        archive.writestr('fixture', content)
    return memory.getvalue()


def sign(content, certificate_pem, schemes=None):
    """Insert a signing block before the central directory.

    schemes: optional list of (block id, PEM) for multi-scheme APKs.
    """
    raw = as_zip(content)
    der = ssl.PEM_cert_to_DER_cert(certificate_pem)
    eocd = raw.rfind(b'PK\x05\x06')
    central = struct.unpack_from('<I', raw, eocd + 16)[0]
    block = signing_block(der, [(i, ssl.PEM_cert_to_DER_cert(p)) for i, p in schemes] if schemes else None)
    eocd_bytes = bytearray(raw[eocd:])
    struct.pack_into('<I', eocd_bytes, 16, central + len(block))
    return raw[:central] + block + raw[central:eocd] + bytes(eocd_bytes)


def sign_archive_apks(path, signers):
    """Rewrite target-files APKs: signers maps an APK module name to a PEM."""
    with zipfile.ZipFile(path) as archive:
        entries = [(info, archive.read(info)) for info in archive.infolist()]
    with zipfile.ZipFile(path, 'w') as archive:
        for info, data in entries:
            module = info.filename.rsplit('/', 1)[-1][:-4] if info.filename.endswith('.apk') else None
            if module in signers:
                data = sign(data, signers[module])
            archive.writestr(info, data)
