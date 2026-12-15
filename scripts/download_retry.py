"""Bounded retries for transient failures while fetching pinned build inputs.

Callers must still validate the returned bytes before saving or using them.
"""
import os
import time
import urllib.error
import urllib.request

MAVEN_CENTRAL = 'https://repo.maven.apache.org/maven2/'


def source(url):
    """Where to fetch a pinned file. TAKU_MAVEN_MIRROR (an https Maven Central mirror, such as
    Google's https://maven-central.storage-download.googleapis.com/maven2) replaces the Maven
    Central prefix; CI sets it because Maven Central rate-limits shared runner addresses
    (HTTP 429). The caller's digest check is unchanged, so the mirror cannot change the bytes."""
    mirror = os.environ.get('TAKU_MAVEN_MIRROR', '').rstrip('/')
    if not mirror or not url.startswith(MAVEN_CENTRAL):
        return url
    if not mirror.startswith('https://'):
        raise ValueError('TAKU_MAVEN_MIRROR must be an https URL')
    return mirror + '/' + url[len(MAVEN_CENTRAL):]


def download(url, *, timeout=30, attempts=4):
    if attempts < 1:
        raise ValueError('attempts must be positive')
    url = source(url)
    for attempt in range(attempts):
        delay = min(2 ** attempt, 30)
        try:
            with urllib.request.urlopen(url, timeout=timeout) as response:
                return response.read()
        except urllib.error.HTTPError as error:
            error.close()
            if error.code not in (408, 429, 500, 502, 503, 504):
                raise
            retry_after = error.headers.get('Retry-After', '') if error.headers else ''
            if retry_after.isdecimal():
                delay = min(max(delay, int(retry_after)), 30)
            if attempt == attempts - 1:
                raise
        except (urllib.error.URLError, TimeoutError, ConnectionError):
            if attempt == attempts - 1:
                raise
        time.sleep(delay)
